# 重庆大唐调度会商聚合接口

> 2026-09-14最终口径：`/station-hydrology` 使用独立页面自动初始化、按降雨源切换并逐源实时计算；不读取HFIDX/ADXLD存库成果，也不按方案名称推断降雨源。请求、返回及页面映射见 `docs/chongqingdatang-consultation-standalone-integration.md`。

> 2026-10-12性能优化：自动模式下每个降雨源使用独立供应商会话，固定4个降雨源可并行实时计算，返回顺序、字段及原成果内容不变；只计算`stations`涉及的预报对象，并去掉计算内部未参与最终返回的重复统计读取。相同接口正在执行时，重复请求返回`meta.code=409`，不再无限等待会话锁。

> 2026-09-04 更新：前两个会商接口默认内置完整初始化，不再要求先打开水文预报页面；userName/fanAn 可省略。下文原“已有会话”前提及示例仅适用于显式 autoInitialize=false。最新约定见仓库 docs/chongqingdatang-consultation-standalone-integration.md。最新24小时已保存成果两个接口不变。

本目录只新增以下两个功能，不修改原 `/forecast/commonData` 接口及其 flag：

- 流域降雨预报
- 各电站水文预报结果

两个接口都沿用现有前端的表单请求方式：

```http
Content-Type: application/x-www-form-urlencoded;charset=UTF-8
```

表单字段仍为 `condition`，值为 JSON 字符串。可以传现有的 `{flag, queryParams}` 包装，也可以直接传参数对象。

## 调用前提

供应商洪水预报组件按 `userName` 保存会话。调用聚合接口前，仍需按原页面顺序完成：

1. `flood_first_init`
2. `flood_default`
3. `flood_initReadConditions`
4. `flood_init`

同一个页面实例应使用独立且固定的 `userName`，不要与另一个正在进行初始化、切源或计算的页面共用。

## 流域降雨预报

```http
POST /flood/forecast/consultation/basin-rainfall
```

`condition` 示例：

```json
{
  "queryParams": {
    "userName": "cq-datang-consultation-01",
    "ly": "乌江流域",
    "fanAn": "洪水预报方案",
    "timeStep": 1,
    "isMax": false,
    "rainSources": [
      {"name": "南瑞气象", "label": "南瑞"},
      {"name": "重庆气象", "label": "重庆"},
      {"name": "三峡气象", "label": "三峡"}
    ],
    "stationUnits": [
      {"stationName": "构皮滩", "ybdx": "构皮滩", "unitId": "实际单元点号"}
    ]
  }
}
```

每个 `sources[]` 元素返回：

- `unitRainfall`：单元预报面雨量，供 GIS 色斑和时间条使用；
- `regionRainfall`：区间预报面雨量；
- `basinRainfall`：流域面雨量；
- `stationRainfall`：`stationUnits` 指定电站的点雨量；
- `rainfallStatistics`：按时次统计各雨量等级下的区间数量。

未传 `rainSources` 时，接口查询并返回当前供应商会话中的全部可用降雨源。

## 各电站水文预报结果

```http
POST /flood/forecast/consultation/station-hydrology
```

`condition` 示例：

```json
{
  "queryParams": {
    "userName": "cq-datang-consultation-02",
    "ly": "乌江流域",
    "fanAn": "洪水预报方案",
    "falx": "小时",
    "timeStep": 1,
    "isMax": false,
    "type": "1",
    "calculate": true,
    "rainSources": [
      {"name": "南瑞气象", "label": "南瑞"},
      {"name": "重庆气象", "label": "重庆"},
      {"name": "三峡气象", "label": "三峡"},
      {"name": "多产品加权", "label": "分权结果"}
    ],
    "stations": [
      {"name": "彭水", "forecastObject": "乌江", "sectionName": "彭水", "regionName": "彭水区间"},
      {"name": "银盘", "forecastObject": "乌江", "sectionName": "银盘", "regionName": "银盘区间"},
      {"name": "马岩洞", "forecastObject": "乌江", "sectionName": "马岩洞", "regionName": "马岩洞区间"},
      {"name": "藤子沟", "forecastObject": "龙河", "sectionName": "藤子沟", "regionName": "藤子沟区间"},
      {"name": "牛栏口", "forecastObject": "龙河", "sectionName": "牛栏口", "regionName": "牛栏口区间"},
      {"name": "角木塘", "forecastObject": "芙蓉江", "sectionName": "角木塘", "regionName": "角木塘区间"},
      {"name": "浩口", "forecastObject": "芙蓉江", "sectionName": "浩口", "regionName": "浩口区间"},
      {"name": "鱼剑口", "forecastObject": "龙河", "sectionName": "鱼剑口", "regionName": "鱼剑口区间"}
    ]
  }
}
```

以上8个电站允许兼容旧传法：`forecastObject` 传电站名时后端会转换为现场真实对象。其他电站的 `forecastObject`、`sectionName` 和降雨源 `name` 必须使用供应商实际配置。`regionName` 可省略，默认取电站名加“区间”。

默认 `calculate=true`：每切换一个降雨源，先调用原 `flood_getAllRegionForeRainMap` 取得区间预报面雨量，再按原 `flood_calculation` 调用链执行一次计算，最后按电站调用原 `flood_achievement_display`。

每个 `sources[].stations[]` 新增：

- `forecastRainfall`：当前电站区间的预报面雨量，含 `available/tableHeader/tableData`；
- `intervalFlow`：从原成果中按 `m_RegQCal/m_RegFPAvgQCal/m_RegFPMaxQCal/m_RegFPMinQCal` 单独抽取的区间流量，含 `available/tableHeader/tableData`；
- `probabilityForecast`：稳定概率预留结构，含 `available/confidenceInterval/probForecast`。现场未配置概率时返回 `false/[]/{}`；
- `regionName`：本电站对应的区间名称。

原 `result` 原样保留已有成果结构，旧前端字段路径不变。新增区间流量直接读取 `intervalFlow`；若当前会话已提前计算好且只查询当前源，可传 `calculate=false`。
