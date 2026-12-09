# 重庆大唐最新24小时已保存预报

本包为新增只读功能，不替换原会商或commonData接口。

- `POST /forecast/consultation/latest-forecast/overview`：四个顶部标签、实测/预报降雨同图数据和覆盖状态。
- `POST /forecast/consultation/latest-forecast/plan-detail`：按完整成果键读取标签对应的保存明细。
- 继续接收`condition`表单JSON字符串，返回原`Message(meta+data)`。
- 已保存成果：HFIDX/ADXLD；实测：原HFWebService出口断面面雨量，需原1小时会话初始化。
- 只支持1小时保存过程；不调用计算、保存、发布、切换源或自动初始化。
- 点号/对象/断面须用现场真实配置；不要套用其他项目点号。
- 详细页面映射、参数、时区、边界、联调例子和验收见项目根目录`docs/chongqingdatang-latest-forecast-frontend-integration.md`。
- 前端可复用示例在`docs/examples/chongqingdatang-latest-forecast.mjs`，尚未改写前端业务页面。
- 无新增数据库脚本、依赖或全局配置。
