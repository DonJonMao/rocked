# Instructions

- Following Playwright test failed.
- Explain why, be concise, respect Playwright best practices.
- Provide a snippet of code with the fix, if possible.

# Test info

- Name: inspection.spec.ts >> 已完成任务的步骤清单保留快照，切换历史任务不受待下发模板影响
- Location: tests/e2e/inspection.spec.ts:406:1

# Error details

```
Test timeout of 45000ms exceeded.
```

```
Error: locator.selectOption: Test timeout of 45000ms exceeded.
Call log:
  - waiting for getByLabel('切换查看任务', { exact: true })

```

# Page snapshot

```yaml
- generic [ref=f1e2]:
  - banner [ref=f1e3]:
    - link "智能穿戴巡检工作台 标准作业 · 现场留证" [ref=f1e4] [cursor=pointer]:
      - /url: "#workspace"
      - generic [ref=f1e11]:
        - text: 智能穿戴巡检工作台
        - generic [ref=f1e12]: 标准作业 · 现场留证
    - navigation "主导航" [ref=f1e13]:
      - button "演示工作台" [ref=f1e14] [cursor=pointer]
      - button "流程模板" [ref=f1e20] [cursor=pointer]
      - button "巡检记录 2" [ref=f1e24] [cursor=pointer]:
        - text: 巡检记录
        - generic [ref=f1e29]: "2"
    - generic [ref=f1e30]:
      - generic [ref=f1e31]: 本地演示
      - button "重新演示" [ref=f1e33] [cursor=pointer]
  - main [ref=f1e37]:
    - generic [ref=f1e38]:
      - generic [ref=f1e39]:
        - generic [ref=f1e40]: WEARABLE INSPECTION
        - heading "巡检演示工作台" [level=1] [ref=f1e41]
        - paragraph [ref=f1e42]: 从任务下发到报告归档，逐项执行，全程留痕。
      - generic [ref=f1e43]:
        - generic [ref=f1e44]: 下发任务
        - generic [ref=f1e50]: 现场检查
        - generic [ref=f1e59]: 报告归档
    - generic [ref=f1e63]:
      - region [ref=f1e64]:
        - generic [ref=f1e65]:
          - heading "任务管理" [level=2] [ref=f1e71]
          - generic [ref=f1e72]: 管理端
        - generic [ref=f1e73]:
          - generic [ref=f1e74]:
            - text: 巡检模板
            - combobox "巡检模板" [ref=f1e75]:
              - option "西柴发与日用油箱巡检 · V1"
              - option "并机室巡检 · V1"
              - option "油库区巡检 · V1"
              - option "1层配电室巡检 · V1"
              - option "2层电池室巡检 · V1"
              - option "3层电池室巡检 · V1"
              - option "4层电池室巡检 · V1"
              - option "冷水机组巡检 · V1"
              - option "冷却塔巡检 · V1"
              - option "循环泵巡检 · V1"
              - option "冷源辅助设施巡检 · V1"
              - option "AHU巡检 · V1"
              - option "机柜例行巡检 · V2" [selected]
          - button "编辑流程模板" [ref=f1e76] [cursor=pointer]
          - generic [ref=f1e82]:
            - text: 目标设备
            - combobox "目标设备" [ref=f1e83]:
              - option "机柜 A03" [selected]
              - option "机柜 A04"
              - option "机柜 B01"
          - paragraph [ref=f1e84]: 示例机房 1 / A 区
          - generic [ref=f1e88]:
            - text: 执行人
            - combobox "执行人" [ref=f1e89]:
              - option "张工（演示）" [selected]
              - option "李工（演示）"
          - button "下发新任务" [ref=f1e90] [cursor=pointer]
          - button "导出 Android task.dispatch" [ref=f1e94] [cursor=pointer]
          - paragraph [ref=f1e98]: 下发后由执行人在眼镜模拟区开始巡检
        - generic [ref=f1e99]:
          - generic [ref=f1e100]:
            - heading "执行步骤" [level=3] [ref=f1e101]
            - generic [ref=f1e102]: 5 步 · V2 快照
          - list [ref=f1e103]:
            - listitem [ref=f1e104]:
              - button "确认巡检设备 已完成，查看记录" [ref=f1e105] [cursor=pointer]:
                - generic [ref=f1e109]:
                  - strong [ref=f1e110]: 确认巡检设备
                  - generic [ref=f1e111]: 已完成 · 查看记录
            - listitem [ref=f1e112]:
              - button "检查柜门与外观 已完成，查看记录" [ref=f1e113] [cursor=pointer]:
                - generic [ref=f1e117]:
                  - strong [ref=f1e118]: 检查柜门与外观
                  - generic [ref=f1e119]: 已完成 · 查看记录
            - listitem [ref=f1e120]:
              - button "新版指示灯检查 已完成，查看记录" [ref=f1e121] [cursor=pointer]:
                - generic [ref=f1e125]:
                  - strong [ref=f1e126]: 新版指示灯检查
                  - generic [ref=f1e127]: 已完成 · 查看记录
            - listitem [ref=f1e128]:
              - button "检查控制面板 已完成，查看记录" [ref=f1e129] [cursor=pointer]:
                - generic [ref=f1e133]:
                  - strong [ref=f1e134]: 检查控制面板
                  - generic [ref=f1e135]: 已完成 · 查看记录
            - listitem [ref=f1e136]:
              - button "提交巡检记录 已完成，查看记录" [ref=f1e137] [cursor=pointer]:
                - generic [ref=f1e141]:
                  - strong [ref=f1e142]: 提交巡检记录
                  - generic [ref=f1e143]: 已完成 · 查看记录
        - generic [ref=f1e144]:
          - text: 切换查看任务
          - combobox "切换查看任务" [ref=f1e145]:
            - option "机柜 A03 · 已完成 · 11/12 09:25:40"
            - option "机柜 A03 · 已完成 · 11/12 09:25:42" [selected]
      - region [ref=f1e146]:
        - generic [ref=f1e147]:
          - heading "眼镜执行预览" [level=2] [ref=f1e148]
          - generic [ref=f1e155]: 眼镜界面模拟
        - generic "眼镜执行视窗" [ref=f1e156]:
          - generic [ref=f1e157]:
            - generic [ref=f1e158]: 现场作业
            - generic [ref=f1e165]: 已完成
          - generic [ref=f1e166]:
            - generic [ref=f1e167]:
              - generic [ref=f1e168]: 当前巡检设备
              - heading "机柜 A03" [level=3] [ref=f1e169]
              - paragraph [ref=f1e170]: 示例机房 1 / A 区
            - generic [ref=f1e174]: ASSET-A03
          - generic [ref=f1e175]:
            - heading "本次巡检已完成" [level=3] [ref=f1e180]
            - paragraph [ref=f1e181]: 全部 5 个步骤已确认并本地保存
            - generic [ref=f1e182]: 检查结论：未发现异常
            - generic [ref=f1e183]:
              - generic [ref=f1e184]: 3 张现场照片
              - generic [ref=f1e185]: 11/12 09:25:43
            - button "查看巡检报告" [ref=f1e186] [cursor=pointer]
          - generic [ref=f1e190]:
            - generic [ref=f1e194]: 记录保存在本机浏览器
            - generic [ref=f1e195]: 5 / 5
        - paragraph [ref=f1e196]: 模拟逐步引导 · 方向键移动焦点，Enter 确认操作
      - region [ref=f1e203]:
        - generic [ref=f1e204]:
          - heading "执行记录" [level=2] [ref=f1e210]
          - generic [ref=f1e211]: 本地记录
        - generic [ref=f1e212]:
          - generic [ref=f1e213]:
            - generic [ref=f1e214]: 任务进度
            - strong [ref=f1e215]: 100%
          - generic [ref=f1e218]:
            - generic [ref=f1e219]:
              - strong [ref=f1e220]:
                - text: "5"
                - generic [ref=f1e221]: / 5
              - generic [ref=f1e222]: 已完成步骤
            - generic [ref=f1e223]:
              - strong [ref=f1e224]: "3"
              - generic [ref=f1e225]: 已保存照片
            - generic [ref=f1e226]:
              - strong [ref=f1e227]: "0"
              - generic [ref=f1e228]: 异常记录
          - generic [ref=f1e229]:
            - generic [ref=f1e230]: 张工（演示）
            - generic [ref=f1e234]: 已完成
          - generic [ref=f1e235]:
            - heading "操作时间线" [level=3] [ref=f1e236]
            - generic [ref=f1e237]: 10 条记录
          - list [ref=f1e238]:
            - listitem [ref=f1e239]:
              - generic [ref=f1e241]:
                - paragraph [ref=f1e242]: 巡检已完成，报告已生成并本地保存
                - time [ref=f1e243]: 11/12 09:25:43
              - button "查看" [ref=f1e244] [cursor=pointer]
            - listitem [ref=f1e245]:
              - generic [ref=f1e247]:
                - paragraph [ref=f1e248]: 完成：检查控制面板 · 正常
                - time [ref=f1e249]: 11/12 09:25:43
              - button "查看" [ref=f1e250] [cursor=pointer]
            - listitem [ref=f1e251]:
              - generic [ref=f1e253]:
                - paragraph [ref=f1e254]: 已本地保存照片：检查控制面板（演示素材）
                - time [ref=f1e255]: 11/12 09:25:42
              - button "查看" [ref=f1e256] [cursor=pointer]
            - listitem [ref=f1e257]:
              - generic [ref=f1e259]:
                - paragraph [ref=f1e260]: 完成：新版指示灯检查 · 正常
                - time [ref=f1e261]: 11/12 09:25:42
              - button "查看" [ref=f1e262] [cursor=pointer]
            - listitem [ref=f1e263]:
              - generic [ref=f1e265]:
                - paragraph [ref=f1e266]: 已本地保存照片：新版指示灯检查（演示素材）
                - time [ref=f1e267]: 11/12 09:25:42
              - button "查看" [ref=f1e268] [cursor=pointer]
            - listitem [ref=f1e269]:
              - generic [ref=f1e271]:
                - paragraph [ref=f1e272]: 完成：检查柜门与外观 · 正常
                - time [ref=f1e273]: 11/12 09:25:42
              - button "查看" [ref=f1e274] [cursor=pointer]
            - listitem [ref=f1e275]:
              - generic [ref=f1e277]:
                - paragraph [ref=f1e278]: 已本地保存照片：检查柜门与外观（演示素材）
                - time [ref=f1e279]: 11/12 09:25:42
              - button "查看" [ref=f1e280] [cursor=pointer]
            - listitem [ref=f1e281]:
              - generic [ref=f1e283]:
                - paragraph [ref=f1e284]: 完成：确认巡检设备
                - time [ref=f1e285]: 11/12 09:25:42
              - button "查看" [ref=f1e286] [cursor=pointer]
            - listitem [ref=f1e287]:
              - generic [ref=f1e289]:
                - paragraph [ref=f1e290]: 开始巡检
                - time [ref=f1e291]: 11/12 09:25:42
              - button "查看" [ref=f1e292] [cursor=pointer]
            - listitem [ref=f1e293]:
              - generic [ref=f1e295]:
                - paragraph [ref=f1e296]: 已下发（演示）：机柜 A03 · 张工（演示）
                - time [ref=f1e297]: 11/12 09:25:42
          - generic [ref=f1e298]:
            - heading "现场留证" [level=3] [ref=f1e299]
            - generic [ref=f1e300]: 3 张
          - generic [ref=f1e301]:
            - button "查看照片：机柜外观（演示素材）.png" [ref=f1e302]:
              - img "机柜外观（演示素材）.png" [ref=f1e303]
              - generic [ref=f1e304]: 演示素材 · 已保存
            - button "查看照片：指示灯正常（演示素材）.png" [ref=f1e305]:
              - img "指示灯正常（演示素材）.png" [ref=f1e306]
              - generic [ref=f1e307]: 演示素材 · 已保存
            - button "查看照片：控制面板（演示素材）.png" [ref=f1e308]:
              - img "控制面板（演示素材）.png" [ref=f1e309]
              - generic [ref=f1e310]: 演示素材 · 已保存
          - button "打开报告" [ref=f1e311] [cursor=pointer]
    - generic [ref=f1e317]:
      - generic [ref=f1e318]: 任务、照片与操作记录保存在当前浏览器
      - generic [ref=f1e322]: 本地存储就绪电脑模拟执行 · 无真实眼镜连接
```

# Test source

```ts
  334 |       context.fillStyle = 'white'; context.font = '28px sans-serif'; context.fillText('CAMERA TEST FRAME', 40, 120);
  335 |       (window as unknown as { cameraStream: MediaStream }).cameraStream = stream;
  336 |       return stream;
  337 |     } });
  338 |   });
  339 |   await open(page); await start(page);
  340 |   await page.getByRole('button', { name: '采集照片', exact: true }).click();
  341 |   const dialog = page.getByRole('dialog', { name: '采集巡检照片' });
  342 |   await dialog.getByRole('button', { name: '开启摄像头', exact: true }).click();
  343 |   await expect(dialog.locator('video')).toBeVisible();
  344 |   await expect.poll(() => dialog.locator('video').evaluate((video: HTMLVideoElement) => video.videoWidth)).toBeGreaterThan(0);
  345 |   await dialog.getByRole('button', { name: '拍照并保存', exact: true }).click();
  346 |   await expect(dialog).not.toBeVisible();
  347 |   expect(await page.evaluate(() => (window as unknown as { cameraStream: MediaStream }).cameraStream.getTracks().every(track => track.readyState === 'ended'))).toBe(true);
  348 |   const saved = await db(page);
  349 |   expect(saved.photos).toHaveLength(1);
  350 |   expect(saved.photos[0].source).toBe('camera');
  351 |   expect(saved.photos[0].isDemo).toBe(false);
  352 | });
  353 | 
  354 | test('模板快照、内部顺序与通用新增检查项，新任务执行新版本', async ({ page }) => {
  355 |   await open(page); await start(page);
  356 |   await page.getByRole('button', { name: '流程模板', exact: true }).click();
  357 |   await page.getByLabel('第 3 步名称', { exact: true }).fill('检查电源指示灯（新版）');
  358 |   await page.getByLabel('第 3 步照片数量', { exact: true }).fill('2');
  359 |   await page.getByRole('button', { name: '新增检查项', exact: true }).click();
  360 |   await page.getByLabel('第 5 步名称', { exact: true }).fill('检查散热通道');
  361 |   await page.getByLabel('第 5 步照片数量', { exact: true }).fill('0');
  362 |   await page.getByLabel('第 5 步必填检查结果', { exact: true }).uncheck();
  363 |   await page.getByRole('button', { name: '上移第 5 步', exact: true }).click();
  364 |   await expect(page.getByLabel('第 4 步名称', { exact: true })).toHaveValue('检查散热通道');
  365 |   await page.getByRole('button', { name: '下移第 4 步', exact: true }).click();
  366 |   await page.getByRole('button', { name: '新增检查项', exact: true }).click();
  367 |   await page.getByRole('button', { name: '删除第 6 步', exact: true }).click();
  368 |   await expect(page.getByLabel('第 1 步名称', { exact: true })).toHaveValue('确认巡检设备');
  369 |   await expect(page.getByLabel('第 6 步名称', { exact: true })).toHaveValue('提交巡检记录');
  370 |   await page.getByRole('button', { name: '保存模板', exact: true }).click();
  371 |   await expect(page.getByText('模板已本地保存为 v2，只影响后续下发任务。', { exact: true })).toBeVisible();
  372 |   await page.getByRole('button', { name: '演示工作台', exact: true }).click();
  373 |   await completePhotoStep(page);
  374 |   await expect(current(page)).toContainText('检查设备指示灯');
  375 |   await completePhotoStep(page);
  376 |   await completePhotoStep(page);
  377 |   await finish(page);
  378 |   let saved = await db(page);
  379 |   expect(saved.tasks[0].templateSnapshot.version).toBe(1);
  380 |   expect(saved.tasks[0].templateSnapshot.steps).toHaveLength(5);
  381 |   await page.getByRole('button', { name: '查看巡检报告', exact: true }).click();
  382 |   await expect(page.getByTestId('inspection-report')).toContainText('模板 v1');
  383 |   await expect(page.getByTestId('inspection-report')).not.toContainText('检查电源指示灯（新版）');
  384 |   await page.getByRole('button', { name: '返回工作台', exact: true }).click();
  385 |   await start(page);
  386 |   await completePhotoStep(page);
  387 |   await expect(current(page)).toContainText('检查电源指示灯（新版）');
  388 |   await photo(page);
  389 |   await page.getByRole('radio', { name: '正常', exact: true }).check();
  390 |   await page.getByRole('button', { name: '完成本步', exact: true }).click();
  391 |   await expect(page.getByText('请先拍摄或选择至少 2 张照片', { exact: false })).toBeVisible();
  392 |   await photo(page);
  393 |   await page.getByRole('button', { name: '完成本步', exact: true }).click();
  394 |   await completePhotoStep(page);
  395 |   await expect(current(page)).toContainText('检查散热通道');
  396 |   await page.getByRole('button', { name: '完成本步', exact: true }).click();
  397 |   await finish(page);
  398 |   saved = await db(page);
  399 |   expect(saved.tasks).toHaveLength(2);
  400 |   expect(saved.tasks[1].templateSnapshot.version).toBe(2);
  401 |   expect(saved.tasks[1].templateSnapshot.steps).toHaveLength(6);
  402 |   expect(saved.photos.filter(item => item.taskId === saved.tasks[0].id)).toHaveLength(3);
  403 |   expect(saved.photos.filter(item => item.taskId === saved.tasks[1].id)).toHaveLength(4);
  404 | });
  405 | 
  406 | test('已完成任务的步骤清单保留快照，切换历史任务不受待下发模板影响', async ({ page }) => {
  407 |   await open(page); await fullTask(page);
  408 |   const first = (await db(page)).tasks[0];
  409 |   const checklist = page.locator('.step-section');
  410 |   await page.getByRole('button', { name: '流程模板', exact: true }).click();
  411 |   await page.getByLabel('第 3 步名称', { exact: true }).fill('新版指示灯检查');
  412 |   await page.getByRole('button', { name: '保存模板', exact: true }).click();
  413 |   await expect(page.getByText('模板已本地保存为 v2，只影响后续下发任务。', { exact: true })).toBeVisible();
  414 |   await page.getByRole('button', { name: '演示工作台', exact: true }).click();
  415 | 
  416 |   async function expectSnapshot(task: Task) {
  417 |     await expect(checklist).toContainText(`${task.templateSnapshot.steps.length} 步 · V${task.templateSnapshot.version} 快照`);
  418 |     await expect(checklist.locator('.step-copy strong')).toHaveText(task.templateSnapshot.steps.map(step => step.title));
  419 |     await expect(checklist.locator('button:disabled')).toHaveCount(0);
  420 |   }
  421 |   await expectSnapshot(first);
  422 |   await page.reload();
  423 |   await expect(page.getByRole('button', { name: '下发新任务', exact: true })).toBeVisible();
  424 |   await expectSnapshot(first);
  425 |   await checklist.getByRole('button', { name: '检查设备指示灯 已完成，查看记录', exact: true }).click();
  426 |   const detail = page.getByRole('dialog', { name: '检查设备指示灯', exact: true });
  427 |   await expect(detail).toContainText('已完成 · 只读');
  428 |   await expect(detail.locator('img')).toHaveCount(1);
  429 |   await page.keyboard.press('Escape');
  430 | 
  431 |   await fullTask(page);
  432 |   const second = (await db(page)).tasks[1];
  433 |   await expectSnapshot(second);
> 434 |   await page.getByRole('combobox', { name: '切换查看任务', exact: true }).selectOption(first.id);
      |                                                    ^ Error: locator.selectOption: Test timeout of 45000ms exceeded.
  435 |   await expectSnapshot(first);
  436 |   await page.getByLabel('巡检模板', { exact: true }).selectOption('chiller');
  437 |   await expectSnapshot(first);
  438 |   await page.getByRole('combobox', { name: '切换查看任务', exact: true }).selectOption(second.id);
  439 |   await expectSnapshot(second);
  440 |   await page.screenshot({ path: 'artifacts/verification-20261112/web-history-snapshot.png', fullPage: true });
  441 | });
  442 | 
  443 | test('报告 JSON、打印、历史只读和多任务隔离', async ({ page }) => {
  444 |   await open(page); await fullTask(page, true);
  445 |   const firstSaved = await db(page);
  446 |   const first = firstSaved.tasks[0];
  447 |   const firstEvents = firstSaved.events.filter(event => event.taskId === first.id).sort((a, b) => (a.sequence ?? 0) - (b.sequence ?? 0) || a.occurredAt.localeCompare(b.occurredAt));
  448 |   await page.getByRole('button', { name: '查看巡检报告', exact: true }).first().click();
  449 |   const report = page.getByTestId('inspection-report');
  450 |   await expect(report).toContainText('机柜 A03');
  451 |   await expect(report).toContainText('张工（演示）');
  452 |   await expect(report.locator('img')).toHaveCount(3);
  453 |   await expect(report.locator('.report-step')).toHaveCount(5);
  454 |   await expect(report).toContainText('开始时间');
  455 |   await expect(report).toContainText('完成时间');
  456 |   for (const timestamp of [first.createdAt, first.startedAt!, first.completedAt!]) {
  457 |     const display = await page.evaluate(value => new Date(value).toLocaleString('zh-CN', { hour12: false }), timestamp);
  458 |     await expect(report).toContainText(display);
  459 |   }
  460 |   await expect(report.locator('.report-audit li')).toHaveCount(firstEvents.length);
  461 |   expect(await report.locator('.report-audit li span').allTextContents()).toEqual(firstEvents.map(event => event.summary));
  462 |   const downloaded = page.waitForEvent('download');
  463 |   await page.getByRole('button', { name: '导出 JSON', exact: true }).click();
  464 |   const download = await downloaded;
  465 |   const downloadPath = await download.path();
  466 |   expect(downloadPath).not.toBeNull();
  467 |   const text = await readFile(downloadPath!, 'utf8');
  468 |   const record = JSON.parse(text);
  469 |   expect(record.task.id).toBe(first.id);
  470 |   expect(record.statistics).toEqual({ completed: 5, total: 5, photos: 3, abnormal: 1, percent: 100 });
  471 |   expect(record.conclusion).toBe('发现异常');
  472 |   expect(record.photos).toHaveLength(3);
  473 |   expect(text).not.toContain('blob:');
  474 |   expect(record.photos.every((item: { mimeType: string; size: number; taskId: string }) => item.mimeType === 'image/png' && item.size > 0 && item.taskId === first.id)).toBe(true);
  475 |   await page.evaluate(() => { window.print = () => { (window as unknown as { printed: boolean }).printed = true; }; });
  476 |   await page.getByRole('button', { name: '打印报告', exact: true }).click();
  477 |   await expect.poll(() => page.evaluate(() => (window as unknown as { printed?: boolean }).printed)).toBe(true);
  478 |   await page.emulateMedia({ media: 'print' });
  479 |   await expect(page.getByRole('button', { name: '打印报告', exact: true })).not.toBeVisible();
  480 |   await expect(page.locator('.no-print:visible')).toHaveCount(0);
  481 |   await expect(report.locator('.report-paper')).toBeVisible();
  482 |   await page.emulateMedia({ media: 'screen' });
  483 |   await page.getByRole('button', { name: '返回工作台', exact: true }).click();
  484 |   await fullTask(page);
  485 |   await page.getByRole('button', { name: /^巡检记录/ }).click();
  486 |   await page.getByRole('button', { name: '查看报告', exact: true }).last().click();
  487 |   await expect(report).toContainText(first.id);
  488 |   await expect(report).toContainText('面板故障指示灯亮，已记录并提交复核');
  489 |   expect(await report.locator('img').count()).toBe(3);
  490 |   await expect(report.locator('.report-audit li')).toHaveCount(firstEvents.length);
  491 |   expect(await report.locator('.report-audit li span').allTextContents()).toEqual(firstEvents.map(event => event.summary));
  492 |   const saved = await db(page);
  493 |   expect(saved.tasks).toHaveLength(2);
  494 |   expect(saved.events.filter(item => item.taskId === first.id).every(item => !item.summary.includes('undefined'))).toBe(true);
  495 |   expect(saved.photos.filter(item => item.taskId === first.id)).toHaveLength(3);
  496 |   expect(saved.photos.filter(item => item.taskId !== first.id)).toHaveLength(3);
  497 | });
  498 | 
  499 | test('管理端可导出 Android task.dispatch 任务文件', async ({ page }) => {
  500 |   await open(page);
  501 |   await dispatch(page);
  502 |   const downloaded = page.waitForEvent('download');
  503 |   await page.getByRole('button', { name: '导出 Android task.dispatch', exact: true }).click();
  504 |   const download = await downloaded;
  505 |   const downloadPath = await download.path();
  506 |   expect(downloadPath).not.toBeNull();
  507 |   const envelope = JSON.parse(await readFile(downloadPath!, 'utf8')) as {
  508 |     type: string;
  509 |     version: number;
  510 |     taskId: string;
  511 |     payload: { template: { id: string }; steps: unknown[]; asset: { code: string } };
  512 |   };
  513 |   expect(envelope).toMatchObject({ type: 'task.dispatch', version: 1 });
  514 |   expect(envelope.taskId).toMatch(/^task-/);
  515 |   expect(envelope.payload.template.id).toBe('template-cabinet-inspection');
  516 |   expect(envelope.payload.asset.code).toBe('ASSET-A03');
  517 |   expect(envelope.payload.steps).toHaveLength(5);
  518 | });
  519 | 
  520 | test('重置取消保留数据，连续三轮重置不残留任务图片和事件', async ({ page }) => {
  521 |   await open(page);
  522 |   for (let round = 0; round < 3; round++) {
  523 |     await start(page); await photo(page);
  524 |     await page.getByRole('button', { name: '重新演示', exact: true }).click();
  525 |     let dialog = page.getByRole('dialog');
  526 |     await dialog.getByRole('button', { name: '取消', exact: true }).click();
  527 |     expect((await db(page)).photos).toHaveLength(1);
  528 |     await page.getByRole('button', { name: '重新演示', exact: true }).click();
  529 |     dialog = page.getByRole('dialog');
  530 |     await dialog.getByRole('button', { name: '确认重置', exact: true }).click();
  531 |     await expect(page.getByRole('button', { name: /^下发(?:新)?任务$/ })).toBeEnabled();
  532 |     const saved = await db(page);
  533 |     expect(saved.tasks).toHaveLength(0);
  534 |     expect(saved.photos).toHaveLength(0);
```