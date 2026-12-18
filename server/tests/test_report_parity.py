"""Real v1 report snapshots, with the same reviewed inputs as Android and Web."""
import gzip
import hashlib
import json
from pathlib import Path

import psycopg
import pytest
from psycopg.types.json import Jsonb
from pydantic import ValidationError

from server.app import ROOT, canonical
from server.models import Report
from .conftest import ADMIN, DEVICE, dispatch, make_report, submit, upload


def read(path: Path):
    return json.loads(path.read_bytes())


CATALOG = read(ROOT / 'seed/building4-catalog.json')
EDGES = read(ROOT / 'tests/fixtures/Glass3_Edges.json')


def test_all_catalog_inputs_use_complete_reports_and_fail_for_the_right_reason():
    resource = ROOT / 'android/protocol/src/test/resources/Glass3_Building4_Cases.json.gz'
    data = gzip.decompress(resource.read_bytes())
    assert hashlib.sha256(data).hexdigest() == 'c678b3b909d3bb5d6e7175318cb083af6896e648ab3dbbb6bf9d2d497fc3136b'
    fixture = json.loads(data)
    cases = fixture['cases']
    assert len(cases) == len({c['id'] for c in cases}) == 1184
    normal = {(c['templateId'], c['stepId']): c['readings'] for c in cases if c['kind'] == 'normal'}
    assert len(normal) == 135
    tasks = {}
    for template in CATALOG['templates']:
        template = template.copy()
        steps = template.pop('steps')
        tid = template['id']
        slot = next(d for d in fixture['dispatches'] if d['templateId'] == tid)
        asset = next(a for a in CATALOG['assets'] if a['id'] == slot['assetId']).copy()
        asset.pop('type')
        tasks[tid] = dict(template=template, steps=steps, asset=asset, schedule=slot['schedule'],
                          assignee={'id': 'host', 'name': '合成输入'})

    def build(tid, task_id):
        row, photos = make_report({'payload': tasks[tid], 'taskId': task_id})
        assert not photos
        for item in row['steps'][1:-1]:
            item['completion']['readings'] = normal[tid, item['step']['id']]
        return row

    # A complete positive control for each template rules out unrelated framing failures.
    for tid in tasks:
        Report.model_validate(build(tid, 'valid-' + tid))

    rejected = {
        'abnormal-missing-note': '缺少说明', 'shutdown-missing-reason': '缺少说明',
        'not-applicable-by-category': '模板不支持', 'required-field': '缺少读数',
        'non-finite': '十进制', 'invalid-option': '无效选项', 'unexpected-normal': '超限读数',
        'exceed-normal': '超限读数', 'boundary-normal': '超限读数', 'exceed-no-note': '缺少说明',
    }
    accepted = 0
    for case in cases:
        report = build(case['templateId'], case['id'])
        target = next(i for i in report['steps'] if i['step']['id'] == case['stepId'])
        target['completion'].update({k: case[k] for k in ('result', 'note', 'readings')})
        report['flaggedStepCount'] = int(case['result'] != 'normal')
        if case['expectedAccepted']:
            done = Report.model_validate(report)
            assert done.steps[target['completion']['revision'] - 1].completion.readings == case['readings'], case
            accepted += 1
        else:
            with pytest.raises(ValidationError) as exc:
                Report.model_validate(report)
            assert rejected[case['kind']] in exc.value.errors()[0]['msg'], case
    assert accepted == 547


def building_report(client, tid):
    template = next(t for t in CATALOG['templates'] if t['id'] == tid)
    schedule = {'date': '2026-12-18', 'timeSlot': '03:00', 'shift': '夜班'}
    envelope, _ = dispatch(client, template=tid, asset=template['assetIds'][0], schedule=schedule)
    return make_report(envelope)[0]


def assert_rejected(client, report, reason):
    result = submit(client, report)
    assert result.status_code == 422, result.text
    assert reason in result.text, result.text
    assert client.get('/api/inspection/reports', headers=ADMIN).json() == []
    assert client.get('/api/inspection/tasks/next', headers=DEVICE).json()['taskId'] == report['taskId']


def assert_archived(client, report):
    assert submit(client, report).status_code == 201
    url = '/api/inspection/reports/' + report['taskId']
    assert client.post(url + '/finalize', headers=DEVICE).json()['state'] == 'complete'
    assert submit(client, report).json()['state'] == 'complete'
    assert client.get('/api/inspection/tasks/next', headers=DEVICE).status_code == 204
    saved = client.get(url, headers=ADMIN).json()
    assert saved['report'] == Report.model_validate(report).model_dump(mode='json', exclude_none=True)
    assert [e['action'] for e in saved['events']].count('report.received') == 1


@pytest.mark.parametrize('tid,result,note,error', [
    ('diesel', 'not_applicable', '当前工况不涉及', '模板不支持'),  # C0004
    ('chiller', 'not_applicable', '   ', '缺少说明'),
    ('chiller', 'not_applicable', '设备未接入', None),
    ('cabinet', 'standby', '备用', '模板不支持'),
    ('cabinet', 'shutdown', '关机', '模板不支持'),
    ('cabinet', 'not_applicable', '无需检查', '模板不支持'),
])
def test_status_category_and_note_before_skip(client, tid, result, note, error):
    report = make_report(dispatch(client)[0])[0] if tid == 'cabinet' else building_report(client, tid)
    report['steps'][1]['completion'].update(result=result, note=note, readings={})
    report['flaggedStepCount'] = 1
    if error:
        assert_rejected(client, report, error)
    else:
        assert_archived(client, report)


@pytest.mark.parametrize('edge', EDGES, ids=lambda x: x['id'])
def test_edge_reports_received_through_api(client, edge):
    report = building_report(client, edge['stepId'].split('-')[0])
    done = next(i['completion'] for i in report['steps'] if i['step']['id'] == edge['stepId'])
    done['readings'] = {'value-1': edge['value']}
    if edge.get('extra'):
        done['readings']['undocumented'] = 'x'
    done.update({k: edge[k] for k in ('result', 'note', 'faultTime') if k in edge})
    report['flaggedStepCount'] = int(done['result'] != 'normal')
    reasons = {'X01': '十进制', 'X02': '十进制', 'X03': '十进制', 'X04': '无效选项',
               'X05': '仅异常项', 'X06': '未定义', 'X10': '超限读数'}
    if edge['expected']:
        assert_archived(client, report)
    else:
        assert_rejected(client, report, reasons[edge['id']])


def test_old_accepted_invalid_result_replays_only_for_identical_device_and_contents(context):
    client, settings = context
    report = Report.model_validate(building_report(client, 'diesel')).model_dump(mode='json', exclude_none=True)
    report['steps'][1]['completion'].update(result='not_applicable', note='旧版已接收的 C0004', readings={})
    report['flaggedStepCount'] = 1
    digest = hashlib.sha256(canonical(report)).hexdigest()
    with psycopg.connect(settings.database_url) as conn:
        conn.execute('INSERT INTO reports(task_id,device_id,payload,digest) VALUES(%s,%s,%s,%s)',
                     (report['taskId'], settings.device_id, Jsonb(report), digest))
    assert submit(client, report).status_code == 200
    detail = client.get('/api/inspection/reports/task-test', headers=ADMIN).json()
    assert detail['report'] == report
    assert [e['action'] for e in detail['events']] == ['task.dispatched']
    report['steps'][1]['completion']['note'] += '修改'
    assert submit(client, report).status_code == 409
    assert client.get('/api/inspection/reports/task-test', headers=ADMIN).json() == detail


def test_file_import_uses_original_template_asset_binding_and_requires_notes(client):
    report = building_report(client, 'chiller')
    report['taskId'] = 'external-offline'
    report['template']['assetIds'] = ['other']
    assert submit(client, report).status_code == 422
    report['template']['assetIds'] = [report['asset']['id']]
    report['steps'][1]['step']['requirements']['abnormalNoteRequired'] = False
    report['steps'][1]['completion'].update(result='abnormal', note=' ')
    report['flaggedStepCount'] = 1
    assert submit(client, report).status_code == 422
    report['steps'][1]['completion']['note'] = '异常说明'
    assert submit(client, report).status_code == 201
    assert submit(client, report).status_code == 200
    assert client.post('/api/inspection/reports/external-offline/finalize', headers=DEVICE).json()['state'] == 'complete'
    assert client.get('/api/inspection/tasks/next', headers=DEVICE).json()['taskId'] == 'task-test'


def test_server_must_not_issue_task_whose_id_already_belongs_to_an_import(client):
    envelope, _ = dispatch(client, task_id='first')
    report, photos = make_report(envelope)
    report['taskId'] = 'offline-first'
    assert submit(client, report).status_code == 201
    report['taskId'] = 'first'
    assert submit(client, report).status_code == 201
    for photo_id, content in photos.items():
        assert upload(client, 'first', photo_id, content).status_code == 200
    assert client.post('/api/inspection/reports/first/finalize', headers=DEVICE).status_code == 200
    body = {'taskId': 'offline-first', 'templateId': 'template-cabinet-inspection', 'assetId': 'asset-a04',
            'assignee': {'id': 'different', 'name': '其他人'}}
    assert client.post('/api/inspection/tasks', json=body, headers=ADMIN).status_code == 409
    assert client.get('/api/inspection/tasks/next', headers=DEVICE).status_code == 204


@pytest.mark.parametrize('mutation', ['asset-result', 'undeclared-key', 'category'])
def test_legacy_file_import_does_not_override_step_or_cabinet_semantics(client, mutation):
    report, _ = make_report(dispatch(client)[0])
    report['taskId'] = 'cabinet-offline'
    if mutation == 'asset-result':
        report['steps'][0]['completion']['result'] = 'normal'
    elif mutation == 'undeclared-key':
        report['steps'][1]['completion']['readings'] = {'stale': 'old'}
    elif mutation == 'category':
        report['template']['category'] = '暖通'
        report['steps'][1]['completion'].update(result='not_applicable', note='跳过')
        report['flaggedStepCount'] = 1
    assert submit(client, report).status_code == 422
    assert client.get('/api/inspection/reports', headers=ADMIN).json() == []


def test_old_import_collision_cannot_finalize_a_different_dispatch(context):
    client, settings = context
    report = Report.model_validate(building_report(client, 'chiller')).model_dump(mode='json', exclude_none=True)
    report['assignee']['id'] = 'offline-worker'
    digest = hashlib.sha256(canonical(report)).hexdigest()
    with psycopg.connect(settings.database_url) as conn:
        conn.execute('INSERT INTO reports(task_id,device_id,payload,digest) VALUES(%s,%s,%s,%s)',
                     (report['taskId'], settings.device_id, Jsonb(report), digest))
    assert client.post('/api/inspection/reports/task-test/finalize', headers=DEVICE).status_code == 409
    assert client.get('/api/inspection/tasks/next', headers=DEVICE).json()['taskId'] == 'task-test'
    assert client.get('/api/inspection/reports/task-test', headers=ADMIN).json()['state'] == 'awaiting_photos'


@pytest.mark.parametrize('mutation', ['category', 'device', 'code', 'threshold', 'slot'])
def test_registered_offline_template_cannot_redefine_its_own_authority(client, mutation):
    report = building_report(client, 'diesel' if mutation == 'category' else 'chiller')
    report['taskId'] = 'imported'
    if mutation == 'category':
        report['template']['category'] = '暖通'
        report['steps'][1]['completion'].update(result='not_applicable', note='跳过', readings={})
        report['flaggedStepCount'] = 1
    elif mutation == 'device':
        report['template']['assetIds'] = ['diesel-west']
        report['asset']['id'] = 'diesel-west'
    elif mutation == 'code':
        report['asset']['code'] = report['steps'][0]['completion']['assetCode'] = 'UNREGISTERED'
    elif mutation == 'slot':
        report['template']['timeSlots'] = ['12:05']
        report['schedule']['timeSlot'] = '12:05'
    else:
        row = report['steps'][3]
        row['step']['fields'][0]['max'] = 1100
        row['completion']['readings']['value-1'] = '958'
    assert submit(client, report).status_code == 422
    assert client.get('/api/inspection/reports', headers=ADMIN).json() == []


def test_compatible_independent_v1_import_does_not_need_server_dispatch(client):
    report = building_report(client, 'chiller')
    report['taskId'] = 'legacy-import'
    report['template'] = {'id': 'external-template', 'name': '独立模板', 'version': 1}
    report.pop('schedule')
    report['asset']['id'] = 'external-asset'
    assert submit(client, report).status_code == 201
    url = '/api/inspection/reports/legacy-import'
    assert client.post(url + '/finalize', headers=DEVICE).json()['state'] == 'complete'
    assert submit(client, report).status_code == 200
    assert client.get(url, headers=DEVICE).json()['report']['asset']['id'] == 'external-asset'


@pytest.mark.parametrize('mutation', ['asset-list', 'slot-list', 'empty-scope', 'duplicate-asset', 'duplicate-slot',
                                      'name', 'location', 'renamed-source', 'bad-shift'])
def test_imported_source_cannot_extend_catalog_scope(client, mutation):
    report = building_report(client, 'chiller')
    report['taskId'] = 'external-source'
    template = report['template']
    if mutation == 'asset-list':
        template['assetIds'].append('diesel-west')
    elif mutation == 'slot-list':
        template['timeSlots'].append('12:05')
    elif mutation == 'empty-scope':
        template.pop('assetIds')
    elif mutation == 'duplicate-asset':
        template['assetIds'].append(report['asset']['id'])
    elif mutation == 'duplicate-slot':
        template['timeSlots'].append(report['schedule']['timeSlot'])
    elif mutation in {'name', 'location'}:
        report['asset'][mutation] = '另一台设备'
    elif mutation == 'renamed-source':
        template['id'] = 'unregistered-copy'
    else:
        report['schedule']['shift'] = '临时班'
    assert submit(client, report).status_code == 422
    assert client.get('/api/inspection/reports', headers=ADMIN).json() == []


def test_older_source_rejected_for_new_import_but_not_existing_dispatch(context):
    client, settings = context
    report = building_report(client, 'chiller')
    with psycopg.connect(settings.database_url) as conn:
        conn.execute("""UPDATE catalog SET payload=jsonb_set(payload,'{version}',to_jsonb(2))
            WHERE kind='template' AND id='chiller'""")
    report['taskId'] = 'stale-import'
    assert submit(client, report).status_code == 422
    assert client.get('/api/inspection/reports', headers=ADMIN).json() == []
    report['taskId'] = 'task-test'
    assert_archived(client, report)


def test_old_unscoped_cabinet_import_still_verifies_registered_asset_and_evidence(client):
    report, photos = make_report(dispatch(client)[0])
    report['taskId'] = 'legacy-cabinet'
    report['template'].pop('assetIds')
    report['template'].pop('timeSlots')
    assert submit(client, report).status_code == 201
    for pid, content in photos.items():
        assert upload(client, report['taskId'], pid, content).status_code == 200
    assert client.post('/api/inspection/reports/legacy-cabinet/finalize', headers=DEVICE).json()['state'] == 'complete'
    assert submit(client, report).json()['state'] == 'complete'
