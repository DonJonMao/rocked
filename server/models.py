"""Version 1 Android wire models. Never trust client-supplied summary counts."""
from datetime import date, datetime
import math
import re
from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field, PrivateAttr, ValidationError, ValidationInfo, field_validator, model_validator

Id = Annotated[str, Field(pattern=r"^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")]
Text = Annotated[str, Field(min_length=1, max_length=500)]
LEGACY_RECEIPT = object()
CABINETS = {"template-cabinet-inspection", "demo-cabinet"}
TIME = re.compile(r"(?:[01][0-9]|2[0-3]):[0-5][0-9]")
FLAGGED = {"abnormal", "shutdown", "standby", "not_applicable"}
DECIMAL = re.compile(r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[Ee][+-]?[0-9]+)?")


def allowed_results(category: str | None) -> set[str]:
    results = {"normal", "abnormal"}
    if category in {"电气", "暖通"}:
        results.update({"standby", "shutdown"})
    if category == "暖通":
        results.add("not_applicable")
    return results


class Model(BaseModel):
    model_config = ConfigDict(extra="forbid")


class TaskReturn(Model):
    reason: str = Field(min_length=1, max_length=200)

    @field_validator("reason")
    @classmethod
    def nonempty(cls, value):
        if not value.strip() or "\x00" in value:
            raise ValueError("请填写退单原因")
        return value.strip()


class Source(Model):
    file: str
    page: int
    section: str


class Template(Model):
    id: Id
    name: Text
    version: int = Field(ge=1)
    category: str | None = None
    description: str | None = None
    source: Source | None = None
    assetIds: list[Id] = Field(default_factory=list)
    timeSlots: list[str] = Field(default_factory=list)


class Asset(Model):
    id: Id
    code: Text
    name: Text
    location: str


class Assignee(Model):
    id: Id
    name: Text


class Schedule(Model):
    date: date
    timeSlot: Text
    shift: Text | None = None

    @field_validator("date", mode="before")
    @classmethod
    def calendar_date(cls, value, info: ValidationInfo):
        # Earlier Pydantic decoding also accepted midnight timestamps and Unix seconds.
        if info.context is LEGACY_RECEIPT or type(value) is date:
            return value
        if not isinstance(value, str) or not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", value):
            raise ValueError("巡检日期格式应为 YYYY-MM-DD")
        return value

    def valid_slot_and_shift(self) -> bool:
        return self.shift in {"白班", "夜班"} and TIME.fullmatch(self.timeSlot) is not None


class Requirements(Model):
    minPhotos: int = Field(default=0, ge=0, le=30)
    resultRequired: bool = False
    abnormalNoteRequired: bool = False
    confirmationRequired: bool = True


class ReadingField(Model):
    id: Id
    label: Text
    kind: Literal["number", "select", "text"]
    unit: str | None = None
    options: list[str] = Field(default_factory=list)
    expected: str | None = None
    min: float | None = None
    max: float | None = None
    minExclusive: bool = False
    maxExclusive: bool = False

    def validate_definition(self):
        if not self.label.strip():
            raise ValueError("检查字段名称不能为空")
        if self.kind == "select":
            if (not self.options or any(not o.strip() for o in self.options)
                    or len(set(self.options)) != len(self.options)
                    or self.expected is not None and self.expected not in self.options):
                raise ValueError("选择字段选项或期望值无效")
        elif self.options or self.expected is not None:
            raise ValueError("非选择字段不能有选项或期望值")
        lo, hi = self.min, self.max
        invalid_bound = any(v is not None and (self.kind != "number" or not math.isfinite(v)) for v in (lo, hi))
        missing_bound = (self.minExclusive and lo is None) or (self.maxExclusive and hi is None)
        empty_range = lo is not None and hi is not None and (
            lo > hi or (lo == hi and (self.minExclusive or self.maxExclusive)))
        if invalid_bound or missing_bound or empty_range:
            raise ValueError("检查字段范围无效")


class Step(Model):
    id: Id
    type: Literal["asset_check", "photo_check", "review_submit"]
    title: Text
    instruction: str = Field(min_length=1, max_length=10000)
    requirements: Requirements
    fields: list[ReadingField] = Field(default_factory=list, max_length=100)


class Completion(Model):
    expectedStepId: Id
    revision: int = Field(ge=1)
    result: Literal["normal", "abnormal", "shutdown", "standby", "not_applicable"] | None = None
    readings: dict[str, str] = Field(default_factory=dict)
    note: str | None = Field(default=None, max_length=10000)
    photoIds: list[Id] = Field(default_factory=list, max_length=30)
    assetCode: str | None = None
    confirmed: bool = False
    faultTime: str | None = None
    completedAt: datetime | None = None

    @field_validator("confirmed", mode="before")
    @classmethod
    def explicit_confirmation(cls, value, info: ValidationInfo):
        if info.context is not LEGACY_RECEIPT and not isinstance(value, bool):
            raise ValueError("确认标记必须为布尔值")
        return value


class Photo(Model):
    photoId: Id
    stepId: Id
    fileName: str = Field(min_length=1, max_length=255)
    mimeType: Literal["image/jpeg", "image/png", "image/webp"]
    width: int = Field(gt=0, le=20000)
    height: int = Field(gt=0, le=20000)
    sha256: str = Field(pattern=r"^[a-fA-F0-9]{64}$")
    sizeBytes: int = Field(gt=0, le=10 * 1024 * 1024)


class ReportStep(Model):
    step: Step
    completion: Completion
    photos: list[Photo] = Field(default_factory=list, max_length=30)


class ReceiptRequest(Model):
    """Only the two idempotent HTTP endpoints opt in to this lookup decoder."""

    _strict_errors: list[dict] | None = PrivateAttr(default=None)

    @classmethod
    def decode_for_lookup(cls, raw, handler):
        try:
            return handler(raw)
        except ValidationError as strict:
            try:
                prior = cls.model_validate(raw, context=LEGACY_RECEIPT)
            except ValidationError:
                raise strict from None
            # Never accept this as a new write or serialize it into the v1 digest.
            prior._strict_errors = strict.errors(include_input=False, include_context=False, include_url=False)
            return prior


class ReportSnapshot(ReceiptRequest):
    """Decode the v1 wire shape before looking up retries from earlier releases."""

    schemaVersion: Literal[1]
    taskId: Id
    generatedAt: datetime
    status: Literal["completed"]
    completedStepCount: int
    totalStepCount: int
    flaggedStepCount: int
    template: Template
    asset: Asset
    assignee: Assignee
    schedule: Schedule | None = None
    steps: list[ReportStep] = Field(min_length=3, max_length=200)


class Report(ReportSnapshot):
    @model_validator(mode="after")
    def validate_evidence(self):
        if self.generatedAt.utcoffset() is None:
            raise ValueError("generatedAt 必须包含时区")
        # New offline reports also need the task guards used on Android. Keep
        # these checks out of ReportSnapshot so archived receipts remain replayable.
        if not self.template.name.strip():
            raise ValueError("模板名称不能为空")
        if not self.assignee.name.strip():
            raise ValueError("执行人姓名不能为空")
        if not self.asset.name.strip() or not self.asset.location.strip():
            raise ValueError("设备名称和位置不能为空")
        if len(set(self.template.assetIds)) != len(self.template.assetIds):
            raise ValueError("模板设备编号重复")
        slots = self.template.timeSlots
        if len(set(slots)) != len(slots) or any(not TIME.fullmatch(t) for t in slots):
            raise ValueError("模板时段无效或重复")
        if self.schedule and not self.schedule.valid_slot_and_shift():
            raise ValueError("班次或巡检时段无效")
        if self.template.assetIds and self.asset.id not in self.template.assetIds:
            raise ValueError("巡检设备不属于所选模板")
        if self.template.id in CABINETS and self.template.category is not None:
            raise ValueError("机柜模板类别无效")
        if self.template.source and self.template.category not in {"电气", "暖通"}:
            raise ValueError("不支持的源表类别")
        if self.schedule and self.template.timeSlots and self.schedule.timeSlot not in self.template.timeSlots:
            raise ValueError("巡检时段不属于所选模板")
        ids = [s.step.id for s in self.steps]
        if len(ids) != len(set(ids)):
            raise ValueError("步骤编号重复")
        if [s.step.type for s in self.steps] != ["asset_check"] + ["photo_check"] * (len(ids) - 2) + ["review_submit"]:
            raise ValueError("步骤必须为设备确认、检查项、提交记录")
        flagged = sum(s.completion.result in FLAGGED for s in self.steps)
        if self.completedStepCount != len(ids) or self.totalStepCount != len(ids) or self.flaggedStepCount != flagged:
            raise ValueError("汇总数量与实际步骤不一致")
        allowed = allowed_results(self.template.category)
        all_photos = set()
        for index, item in enumerate(self.steps):
            step, done, photos = item.step, item.completion, item.photos
            if not step.title.strip() or not step.instruction.strip():
                raise ValueError("检查步骤信息不完整")
            if step.type != "photo_check" and step.fields:
                raise ValueError("设备核验和提交记录不能要求填写读数")
            if step.type == "photo_check" and self.template.id in CABINETS and step.requirements.minPhotos < 1:
                raise ValueError("旧机柜检查项至少需要一张照片")
            field_ids = {f.id for f in step.fields}
            if len(field_ids) != len(step.fields):
                raise ValueError("检查字段编号重复")
            for field in step.fields:
                field.validate_definition()
            if done.expectedStepId != step.id or done.revision != index + 1:
                raise ValueError("步骤编号或提交顺序不一致")
            if step.type in {"asset_check", "review_submit"} and not done.confirmed:
                raise ValueError("未确认设备或最终记录")
            if step.type == "asset_check" and (done.assetCode or "").strip() != self.asset.code:
                raise ValueError("资产码不匹配")
            photo_ids = [p.photoId for p in photos]
            if len(photo_ids) != len(set(photo_ids)) or len(done.photoIds) != len(set(done.photoIds)) or set(photo_ids) != set(done.photoIds):
                raise ValueError("照片元数据与步骤引用不一致")
            if any(p.stepId != step.id or p.photoId in all_photos for p in photos):
                raise ValueError("照片绑定了错误的步骤")
            all_photos.update(photo_ids)
            if len(photos) < step.requirements.minPhotos:
                raise ValueError("步骤缺少所需照片")
            if step.type != "photo_check" and not step.requirements.resultRequired and done.result is not None:
                raise ValueError("本步未配置检查结果")
            if step.requirements.resultRequired and not done.result:
                raise ValueError("缺少检查结果")
            if done.result is not None and done.result not in allowed:
                raise ValueError("该模板不支持此检查状态")
            if done.result in FLAGGED and not (done.note or "").strip():
                raise ValueError("异常或停机状态缺少说明")
            if done.faultTime and (done.result != "abnormal" or not TIME.fullmatch(done.faultTime)):
                raise ValueError("仅异常项可填故障发现时间，格式应为 HH:mm")
            if set(done.readings) - field_ids:
                raise ValueError("存在未定义的检查字段")
            if done.result in {"shutdown", "standby", "not_applicable"}:
                continue
            for field in step.fields:
                raw = done.readings.get(field.id, "")
                if not raw.strip():
                    raise ValueError(f"缺少读数：{field.label}")
                if field.kind == "select" and raw not in field.options:
                    raise ValueError(f"无效选项：{field.label}")
                outside = field.expected is not None and raw != field.expected
                if field.kind == "number":
                    if not DECIMAL.fullmatch(raw.strip()):
                        raise ValueError("读数必须为十进制数字")
                    value = float(raw)
                    if not math.isfinite(value):
                        raise ValueError("读数必须为有限数字")
                    outside = outside or (field.min is not None and (value <= field.min if field.minExclusive else value < field.min))
                    outside = outside or (field.max is not None and (value >= field.max if field.maxExclusive else value > field.max))
                if outside and (done.result != "abnormal" or not (done.note or "").strip()):
                    raise ValueError(f"超限读数需登记异常和说明：{field.label}")
        return self


class DispatchRequest(ReceiptRequest):
    taskId: Id
    templateId: Id
    assetId: Id
    assignee: Assignee
    schedule: Schedule | None = None
    deviceId: Id = "phone-01"
