# 智能体水情数据接口

接口用于按“过去天数 + 电站名称 + 指标名称”查询历史与实时水情，并返回前端可直接绘图的时间序列。

## 请求

`GET/POST /agent/data/query`（部署配置带 `/flood` 上下文时，完整地址为 `/flood/agent/data/query`）

| 参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `day` | Integer | 是 | 查询过去几天；流量/水位为1～365，面雨量按当前供应商“前延展示时段”配置为1～120 |
| `name` | String | 是 | 流量/水位传预报断面名称；区间面雨量传 `regionName`；流域面雨量传 `bsnName`；均支持唯一简称 |
| `type` | String | 是 | 入库流量、出库流量、区间面雨量、流域面雨量、水位；传 `面雨量` 时根据配置中的 `name` 自动识别流域或区间 |

示例：

```http
GET /agent/data/query?day=3&name=沙沱&type=入库流量
```

## 返回

- `data.chartTitle`：智能体可直接使用的图表标题，使用配置匹配后的标准名称生成，例如 `沙沱过去3天入库流量图`；
- `data.chartSeries`：系列名称、单位、图形类型和数值字段；
- `data.chartData`：前端绘图主数据，每项为 `{time, value}`；
- `data.points`：带 `source` 的完整点列；流量、水位和面雨量均使用 `SUPPLIER`；
- `data.summary`：数量、最小值、最大值、平均值和最新值；
- 查询不到数据时仍返回成功，数组为空，并通过 `data.warning` 提示。

流量/水位不再由智能体接口直接合并数据库记录，返回结果与页面单站结果使用同一套供应商历史序列。供应商会根据 `HFWindowConf.xml` 中的 `isObservedInflow`、`isObservedOutflow`、`isObservedZ` 开关过滤 `getSecObservedListMap` 的返回行；智能体查询不应受页面曲线显隐设置影响，因此后台只为智能体专用供应商会话生成启用这三个实况项的临时窗口配置。现场 `HFWindowConf.xml` 不会被修改，网页原会话也不受影响。

## 测点规则

- 入库流量：读取断面选中 `HFDataSource.flowid`；
- 出库流量：读取断面选中 `HFDataSource.outflowID`；
- 水位：读取断面选中 `HFDataSource.staqeID`；
- 区间/流域面雨量：不在智能体接口内读取测点或计算权重，直接调用供应商已经计算面雨量的方法；
- 不再查询 `SD_DSP_TOPO_RESERVOIR`，也不再通过对象号拼接测点后缀；
- 配置值为空或为 `-99` 时返回“未配置对应数据源”，不会查询其他电站的数据。

入库、出库和水位复用页面单站接口底层的 `getSecObservedListMap`，不再直接查询或合并 `HOURDB/REAL`。后台建立独立供应商会话并完成初始化：1～10天选择“小时”方案并设置小时数，大于10天选择“日”方案并设置天数；数值精度直接保留供应商单站接口返回结果，智能体接口不再额外四舍五入。超过日方案单次120天上限时，后台分段调用供应商并按时间合并，因此仍支持原接口1～365天的查询范围。历史流域面雨量调用 `getBasinRainDataList(..., true)`；普通 XML 区间调用 `getHisRegionRainMap(...)`；梯级电站区间调用 `getOutSecRainDataMap(..., true)` 取得各下游站的历史出断面面雨量并按相同时次累计。当前配置中的锦东是中间断面“泸宁”，没有独立出断面，因此使用供应商的“锦屏-泸宁/泸宁区间”历史区域成果兼容。调用方仍然只请求 `/agent/data/query`，不需要另调初始化接口，返回字段保持不变。

历史梯级区间也支持站名和别名，例如：

```http
GET /agent/data/query?day=3&name=木绒到长海&type=区间面雨量
GET /agent/data/query?day=3&name=两河口到锦屏一级&type=面雨量
```

规则与未来区间一致：上游端点不计、下游端点计入。`木绒到长海=长海`，`木绒到锦西=长海+锦西`。只传一个梯级电站时自动解释为“紧邻上游电站到当前电站”，例如 `name=二滩` 等价于 `name=官地到二滩`。

## 未来流域/区间面雨量

`GET/POST /agent/data/forecast-rainfall` 用于查询未来面雨量，部署配置带 `/flood` 上下文时完整地址为 `/flood/agent/data/forecast-rainfall`。

| 参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `day` | Integer | 是 | `1～10` 使用小时方案；大于10使用日方案，最终范围按供应商“预报时段”配置校验 |
| `name` | String | 是 | 流域面雨量传流域名称；未来区间面雨量可传梯级上、下游两个端点，例如 `木绒到锦西`；也可只传下游电站，例如 `二滩` 自动表示 `官地到二滩` |
| `type` | String | 是 | `流域面雨量` 或 `区间面雨量`；也可传 `面雨量`，后台根据配置中的 `name` 自动识别流域或区间 |
| `rainSource` | String | 否 | 兼容保留字段，当前接口忽略该值，固定使用 `省气象局_5km_3h10d` |

```http
GET /agent/data/forecast-rainfall?day=3&name=雅砻江流域&type=流域面雨量
GET /agent/data/forecast-rainfall?day=3&name=木绒到锦西&type=区间面雨量
GET /agent/data/forecast-rainfall?day=3&name=两河口到锦屏一级&type=面雨量
GET /agent/data/forecast-rainfall?day=3&name=木绒以上&type=区间面雨量
GET /agent/data/forecast-rainfall?day=3&name=两河口&type=流域面雨量
```

未来查询首站名称适配：`木绒`、`两河口`、`木绒以上`、`两河口以上` 均表示木绒（两河口）以上。
上述名称支持 `type=区间面雨量`、`面雨量`，以及兼容传法 `流域面雨量`。
后台只取两河口单站成果的 `type=rain` 序列，不累加其他电站，标题统一为
`木绒以上未来N天区间面雨量图`，返回字段不变。其他名称的流域/梯级区间识别沿用原规则。

接口所有天数固定使用 `省气象局_5km_3h10d`。即使调用方传入其他 `rainSource`，
后台也不会切换雨源。该雨源名义预报长度为10天；查询超过10天时，前10天使用
供应商实际结果，日方案时间轴继续补足到请求天数，雨源结束后的尾部日期返回 `value=0`，
不使用30天/35天/45天雨源续接。供应商完全没有返回时仍按无数据处理，不伪造全零过程。
供应商时段配置虽然允许到120天，但当前最长雨源名称标示为45天，超过45天时实际
有多少数据以供应商返回为准，不会由接口补值。

接口不再自行查雨量表、拆分时段、计算权重或按日聚合。后台使用独立供应商会话，按供应商真实生命周期调用 `HFWebService.initialize`、`initReadConditions`、`setTimePeriods`、`readData`、`readRainDataBySource`。流域面雨量读取供应商流域成果；梯级区间面雨量先执行 `forecast`，再复用单站结果接口底层的 `getSecForecastListMap` 读取各站 `type=rain` 序列，并在相同时次求和。供应商计算所需的前延历史数据只在后台参与计算；响应按本次起报时刻过滤，仅保留起报时刻及其后的未来数据。`initReadConditions` 必须先创建供应商运行条件，之后才能设置时段。1～10天使用“小时”方案，大于10天使用“日”方案，数据时间尺度以供应商返回为准。当前生产配置的日方案允许1～120天，但具体有多少数值仍受所选雨源实际预报长度限制。

响应字段不变，只返回 `chartTitle`、`unit`、`chartType` 和可直接绘图的 `chartData`；每个数据点严格为 `{time, value}`，时间格式固定为 `yyyy-MM-dd HH:mm:ss`。供应商无数据时另返回简短的 `warnings`。

未来面雨量响应也返回 `data.chartTitle`，例如 `雅砻江流域未来3天流域面雨量图`、
`木绒到锦西未来3天区间面雨量图`。

梯级顺序及别名为：`木绒（两河口）→长海（杨房沟）→锦西（锦屏一级）→锦东（锦屏二级）→官地→二滩→若水（桐子林）`。括号内是同一电站别名，端点可用标准名或别名混传。区间结果按“上游端点不计、下游端点计入”的规则累计：`木绒到长海=长海单站雨量`，`木绒到锦西=长海单站雨量+锦西单站雨量`。只传一个电站时表示该站与紧邻上游站之间的区间，例如 `二滩=官地到二滩`；木绒是首站，单独传木绒无法推断上游区间。反向传参或包含两个以上端点会返回参数错误。

## 年度多尺度入库流量

`GET/POST /agent/data/annual-query` 按电站、年份一次返回小时、日、旬、月四种尺度。
部署带 `/flood` 上下文时，完整地址为 `/flood/agent/data/annual-query`。

```http
GET /agent/data/annual-query?name=二滩&year=2025&type=入库流量
```

参数：`name` 为配置中的预报电站名称，`year` 为1901至当前年，`type` 当前只支持
`入库流量`。电站入库点号来自小时方案 `foreObj` 的直接 `outSection/HFDataSource.flowid`。

四种尺度严格读取对应生产表，不在接口内聚合：

| 返回键 | 尺度 | 数据表 |
| --- | --- | --- |
| `data.scales.hour` | 小时 | `HOURDB` |
| `data.scales.day` | 日 | `DAYDB` |
| `data.scales.tenDay` | 旬 | `DAY10DB` |
| `data.scales.month` | 月 | `MONTHDB` |

每个尺度的 `chartData[]` 固定包含：`time`（后时标转换后的业务标准时间）、`period`（中文周期标签）、
`value`（所查年份按 `AVGV` 优先、为空回退 `V`）、
`lastYearValue`（同表上一年同期按 `AVGV` 优先、为空回退 `V`）和 `lastYearTime`。闰年2月29日没有上一年对应日期时，去年同期返回
`null`，不挪到2月28日。`-99` 按缺测返回 `null`，其他流量数值按供应商口径保留3位有效数字。

与供应商页面一致，接口剔除分、秒或毫秒不为0的记录，流量值规整为3位有效数字。

小时、日不返回 `multiYearAverage`，对应表头、曲线及 `multiYearAverageCount` 也不返回。
旬、月另有 `multiYearAverage`：旬取 WDS.DISPATCHGRAPH 的 Z1～Z36，月取
WDS.YAVGFLUX 的 M1～M12，均按 CENID 查询。匹配转换后业务时标的旬/月，不使用历史表 AVGV
充当多年平均，也不回退上一年 AVGV；缺测返回 null。
多年平均点号为人工修正天然入库点号（不改变当年/去年同期 flowid）：
两河口/木绒=300020462000390601；杨房沟/长海=300020862000390601；
锦西/锦屏一级=300020962000390601；锦东/锦屏二级=300021062000390601；
官地=300021162000390601；二滩=300021262000390601；若水/桐子林=300021362000390601。

四张表均按后时标读取。后台按供应商规则将数据库时间回退一个对应尺度（小时、日、旬、月）
后再确定年度和输出 `time`，查询数据库时也同步将年度边界向后移动一个尺度。

前端使用每个尺度的 `tableHeader`、`chartSeries` 和 `chartData` 直接绘制三条曲线。
统一入口兼容标识为 `flood_agent_annual_data_query`，参数仍放在 `queryParams` 中。
