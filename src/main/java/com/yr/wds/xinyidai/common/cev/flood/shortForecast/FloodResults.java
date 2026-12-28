package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.date.*;
import cn.hutool.core.io.FileUtil;
import cn.hutool.core.map.BiMap;
import cn.hutool.core.map.MapUtil;
import cn.hutool.core.util.ArrayUtil;
import cn.hutool.core.util.NumberUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.core.util.XmlUtil;
import cn.hutool.http.HttpStatus;
import cn.hutool.json.JSONUtil;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson.TypeReference;
import com.nari.slsd.hps.dbmgr.conf.DBManager;
import com.nari.slsd.hps.dbmgr.conf.SqlManager;
import com.nari.slsd.hydro.backend.HFWebService;
import com.nari.slsd.hydro.backend.HydroForecastObj;
import com.nari.slsd.hydro.backend.hf.model.SchemeModel.HFForeObj;
import com.nari.slsd.hydro.backend.hf.model.SchemeModel.HFScheme;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFPreStation;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSchRegion;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSchUnit;
import com.nari.slsd.hydro.backend.hf.model.TopologyModel.HFSection;
import com.nari.slsd.hydro.backend.hf.model.window.HFWindowSpnParam;
import com.nari.slsd.hydro.backend.unified.base.util.DataTransferUtil;
import com.nari.slsd.hydro.backend.unified.base.util.RSTime;
import com.nari.slsd.hydro.backend.unified.constant.EnumConstant;
import com.nari.slsd.hydro.backend.unified.constant.FilePathConstant;
import com.nari.slsd.hydro.backend.unified.dbi.HFDatabaseDoc;
import com.nari.slsd.hydro.backend.unified.dobj.*;
import com.nari.slsd.rsdss.resources.StringConstant;
import com.sgepri.ce.db.ResultSetInterface;
import com.sgepri.ce.db.util.DBOpUtil;
import com.sgepri.ce.db.util.DBSplitUtil;
import com.sgepri.ce.util.TimeFunc;
import com.yr.wds.xinyidai.common.cev.flood.config.HFAutoForeFloodService;
import com.yr.wds.xinyidai.common.cev.flood.agentdata.YalongNaturalFlowCalculator;
import com.yr.wds.xinyidai.common.cev.flood.enums.SequenceType;
import com.yr.wds.xinyidai.common.cev.flood.util.*;
import org.apache.commons.lang.ArrayUtils;
import org.apache.commons.lang.StringUtils;
import org.dom4j.DocumentException;
import org.dom4j.io.SAXReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.PropertySource;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.annotation.PostConstruct;
import java.io.File;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.DecimalFormat;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.*;
import java.util.Date;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

@PropertySource(value = {"classpath:floodConfig.properties",}, encoding = "utf-8")
@Component
public class FloodResults {
    private static com.yr.wds.xinyidai.common.cev.flood.thiessen.MapRainStations mapRainStations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMapRainStations(com.yr.wds.xinyidai.common.cev.flood.thiessen.MapRainStations source) {
        mapRainStations = source;
    }


    /** 供应商定义的运行时虚拟降雨源名称，不能作为真实气象产品提交权重或查询数据库。 */
    private static final String MULTI_SOURCE_WEIGHTED_RAIN_NAME = "多产品加权";

    /** 多站成果接口按雅砻江拓扑累计大区间流量时使用的可选业务类型。 */
    private static final String NATURAL_FLOW_TYPE = "天然流量";

    /** 多站成果接口按业务电站边界合并局部区间流量时使用的可选业务类型。 */
    private static final String INTERVAL_FLOW_TYPE = "区间流量";

    /** 供应商定义的四类大区间流量成果。 */
    private static final Set<String> WHOLE_REGION_FLOW_DATA_SETS = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(
                    "m_WholeRegQCal",
                    "m_WholeRegFPAvgQCal",
                    "m_WholeRegFPMaxQCal",
                    "m_WholeRegFPMinQCal")));

    private static final String NATURAL_FLOW_SERIES_SEPARATOR = "\u001f";

    private static int defaulttype;

    private static Map<String, String> typeMap;
    @Value("${type}")
    private int type;

    @Value("${shortTerm.hWindow}")
    private String shortTermHWindow;

    @Value("${shortTerm.hfScheme}")
    private String shortTermHfScheme;

    @Value("${flow.senids}")
    private String flow_senids;
    private static JSONObject flowSenids;

    private static File hWindow;

    private static File hfScheme;

    @Value("${service.cron.saveabnormalweather.isMajor}")
    private boolean isMajor;
    private static boolean ISMAJOR;

    @Value("${watershedStatistics.dm}")
    private String watershedStatisticsDm;
    private static String WATERSHEDSTATISTICS_DM;

    @Value("${watershedStatistics.river}")
    private String watershedStatisticsRiver;
    private static String WATERSHEDSTATISTICS_RIVER;

    @Value("${watershedStatistics.basinName}")
    private String watershedStatisticsBasinName;
    private static String WATERSHEDSTATISTICS_BASINNAME;

    @Value("${watershedStatistics.foreObjName}")
    private String watershedStatisticsForeObjName;
    private static String WATERSHEDSTATISTICS_FOREOBJNAME;

    @Value("${watershedStatistics.weights}")
    private String watershedStatisticsWeights;
    private static double[] WATERSHEDSTATISTICS_WEIGHTS;

    @PostConstruct
    public void init() {
        this.defaulttype = type;

        //读取前端的中英文配置
        String chorEn = JsonToObjUtil.getChineseOrEnglish();

        //先获取相对地址的conf文件，如果不存在获取floodConfig.properties配置文件中的地址
        boolean flag = FileUtil.exist(System.getProperty("user.dir") + "/conf/forecast");

        if (flag) {
            this.hWindow = new File(System.getProperty("user.dir") + "/conf/forecast/HFWindowConf.xml");

            this.hfScheme = new File(System.getProperty("user.dir") + "/conf/forecast/HFSchemeConf.xml");
        } else {
            this.hWindow = new File(shortTermHWindow);

            this.hfScheme = new File(shortTermHfScheme);
        }

        flowSenids = JSON.parseObject(new String(flow_senids.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8));

        hfWebService = new HFWebService(chorEn, this.hWindow, this.hfScheme);

        this.typeMap = hfWebService.getInternationalMap();

        ISMAJOR = isMajor;
        WATERSHEDSTATISTICS_DM = new String(watershedStatisticsDm.getBytes(StandardCharsets.ISO_8859_1)).replaceAll(" ", "");
        WATERSHEDSTATISTICS_RIVER = new String(watershedStatisticsRiver.getBytes(StandardCharsets.ISO_8859_1)).replaceAll(" ", "");
        WATERSHEDSTATISTICS_BASINNAME = new String(watershedStatisticsBasinName.getBytes(StandardCharsets.ISO_8859_1)).replaceAll(" ", "");
        WATERSHEDSTATISTICS_FOREOBJNAME = new String(watershedStatisticsForeObjName.getBytes(StandardCharsets.ISO_8859_1)).replaceAll(" ", "");
        String[] strArray = watershedStatisticsWeights.replaceAll(" ", "").split(",");
        WATERSHEDSTATISTICS_WEIGHTS = new double[strArray.length];
        for (int i = 0; i < strArray.length; i++) {
            WATERSHEDSTATISTICS_WEIGHTS[i] = Double.parseDouble(strArray[i]);
        }
    }

    private static boolean wholeRegionMapRainfallEnabled = false;

    @Value("${flood.map.whole-region-rainfall:false}")
    public void setWholeRegionMapRainfallEnabled(boolean enabled) {
        wholeRegionMapRainfallEnabled = enabled;
    }

    public static HFWebService hfWebService = null;


    private static List<HFSection> hfSectionList = new LinkedList<>();

    private static String TIME_STYLE = "Time";

    /**
     * 页面默认选项。可选 falx 仅决定返回的数据时段列表和单位，不切换用户预报会话。
     * 未传或空白 falx 保留旧行为（第一个方案）；传值须为 faList 中的准确方案名。
     */
    public static Message defaultData(JSONObject params) {

        Map<String, Object> result = new HashMap<>();

//       HFWebService hfWebService = new HFWebService();

        //方案类型
        List<String> faList = hfWebService.getAllSchemeNameList();

        String requestedSchemeName = params.getString("falx");
        if (StrUtil.isNotBlank(requestedSchemeName) && !faList.contains(requestedSchemeName)) {
            return new Message().error(400, "falx无效，请使用faList中的方案名称");
        }


        //获取所有的预报模式
        List<String> ybList = hfWebService.getAllForeModelList();

        //根据方案类型获取所有得流域
        Map<String, List<String>> lyMap = new HashMap<>();

        //所有预报对象
        Map<String, List<String>> ybObList = new HashMap<>();

        //类型对应的时间
        Map<String, String> timeMap = new HashMap<>();

        faList.forEach(x -> {
            List<String> lyList = hfWebService.getAllBasinNameList(x);
            lyMap.put(x, lyList);


            //获取指定方案下某一个流域下的所有预报对象
            lyList.forEach(k -> {
                List<String> l = hfWebService.getAllForeObjNameList(x, k);   //=>方案类型名，流域名
                ybObList.put(k, l);
            });

            //获取页面显示的时间
            Calendar calendar = hfWebService.getForecastBTime(params.getString("userName"), x);

            HFSchemeType type = HFSchemeType.getSchemeTypeByName(x);
            RSTime.RSTimeType timeType = type.getTimeType();

            //RSTime.RSTimeType timeType = RSTime.RSTimeType.getTimeTypeByDescription(x);

            String time = DataTransferUtil.CalendarToString(calendar, timeType, RSTime.RSTimeFormat.LINE);

            timeMap.put(x, time);
        });

        String currentSchemeName = StrUtil.isNotBlank(requestedSchemeName)
                ? requestedSchemeName : (faList.isEmpty() ? null : faList.get(0));
        HFSchemeType currentSchemeType = StrUtil.isBlank(currentSchemeName)
                ? null
                : HFSchemeType.getSchemeTypeByName(currentSchemeName);
        RSTime.RSTimeType currentTimeType = currentSchemeType == null
                ? null
                : currentSchemeType.getTimeType();
        String timeUnit = StrUtil.nullToEmpty(currentSchemeName)
                .replaceFirst("^\\d+", "")
                .trim();
        List<Integer> foreRainShowStepList = getForeRainShowStepList(
                currentTimeType == null ? null : currentTimeType.name());

        result.put("faList", faList);       //方案类型
        result.put("foreRainShowStepList", foreRainShowStepList); //预报降雨展示步长
        result.put("foreRainShowStepUnit", timeUnit); //预报降雨展示步长单位
        result.put("ybList", ybList);       //预报模式
        result.put("lyMap", lyMap);         //流域
        result.put("ybObList", ybObList);   //预报对象
        result.put("timeList", timeMap);


        return new Message().ok(666, "success").addData("data", result);

    }

    private static List<Integer> getForeRainShowStepList(String timeTypeName) {
        if (StrUtil.isBlank(timeTypeName)) {
            return Collections.emptyList();
        }

        List<Integer> defaultSteps = Arrays.asList(1, 3);
        File windowConfig = hWindow != null
                ? hWindow
                : new File(System.getProperty("user.dir") + "/conf/forecast/HFWindowConf.xml");
        if (!windowConfig.isFile()) {
            return defaultSteps;
        }

        try {
            Document document = XmlUtil.readXML(windowConfig);
            NodeList configs = document.getElementsByTagName("RainShowTimeStep");
            for (int i = 0; i < configs.getLength(); i++) {
                Element config = (Element) configs.item(i);
                String timeType = getFirstElementText(config, "timeType");
                if (!timeTypeName.equalsIgnoreCase(StrUtil.trim(timeType))) {
                    continue;
                }

                String stepsText = getFirstElementText(config, "steps");
                List<Integer> steps = Arrays.stream(StrUtil.nullToEmpty(stepsText).split(","))
                        .map(String::trim)
                        .filter(StrUtil::isNotBlank)
                        .filter(NumberUtil::isInteger)
                        .map(Integer::valueOf)
                        .filter(step -> step > 0)
                        .distinct()
                        .collect(Collectors.toList());
                return steps.isEmpty() ? defaultSteps : steps;
            }
        } catch (Exception ignored) {
            return defaultSteps;
        }
        return defaultSteps;
    }

    private static String getFirstElementText(Element parent, String tagName) {
        NodeList nodes = parent.getElementsByTagName(tagName);
        return nodes.getLength() == 0 ? null : nodes.item(0).getTextContent();
    }


    //获取流域信息
    public static Set<String> getRiverBasin() {

        Set<String> riverBasin = new HashSet<>();

        //方案类型
        List<String> faList = hfWebService.getAllSchemeNameList();

        faList.forEach(x -> {
            List<String> lyList = hfWebService.getAllBasinNameList(x);

            riverBasin.addAll(lyList);
        });

        return riverBasin;
    }


    public static Message initReadConditions(JSONObject jsonObject) throws Exception {

        String time = jsonObject.getString("time");

        String falx = jsonObject.getString("falx");

        String userName = jsonObject.getString("userName");

        HFSchemeType type = HFSchemeType.getSchemeTypeByName(falx);
        RSTime.RSTimeType timeType = type.getTimeType();

        //根据时间字符串获取时间类型
        //RSTime.RSTimeType timeType = RSTime.RSTimeType.getTimeTypeByDescription(falx);
        //将时间转Calendar
        Calendar foreBTime = DataTransferUtil.stringToCalendar(time, timeType, RSTime.RSTimeFormat.LINE);

        List<String> foreObjNameVec = JSONObject.parseArray(jsonObject.getString("ybdx"), String.class);

        hfWebService.initReadConditions(userName, jsonObject.getString("falx"), jsonObject.getString("ybms"), foreBTime, jsonObject.getString("ly"), foreObjNameVec);

        return new Message().ok(HttpStatus.HTTP_OK, "success");
    }

    public static Message runoffParam(JSONObject params) {

        String userName = params.getString("userName");
        String schemeName = params.getString("schemeName");
        Map<HFSchUnit, Map<String, String>> map = hfWebService.getUnitParamMap(userName, schemeName);

        Map<String, Map<String, String>> answer = new HashMap<>();
        for (HFSchUnit hfSchUnit : map.keySet()) {

            Map<String, String> v = map.get(hfSchUnit);
            v.put("name", hfSchUnit.getName());
            answer.put(hfSchUnit.getId(), v);
        }


        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("data", answer);
    }

    public static Message init(JSONObject jsonObject) throws Exception {

        String userName = jsonObject.getString("userName");

        List<String> foreObjNameVec = JSONObject.parseArray(jsonObject.getString("ybdx"), String.class);

        Map<String, Object> initMap = hfWebService.readData(userName);

        Map<String, String> nameMap = new HashMap<>();

        foreObjNameVec.forEach(x -> {
            nameMap.put(x, x);
            //对应方法：static List<String> getAllSectionNameByForeObj(String schemeTypeStr, String basinName,String foreObjName)
            //传入参数：方案类型名，流域名，预报对象名
            List<HFSection> l = hfWebService.getAllSectionByForeObj(jsonObject.getString("falx"), jsonObject.getString("ly"), x);

            //将所有断面保存在全局变量
            hfSectionList.addAll(l);

            l.forEach(k -> {
                nameMap.put(k.getName(), x);
            });
        });

        List<String> list = Arrays.asList("1,3,6".split(","));

        //页面功能：获取某个流域下所有断面历史流量的最大最小值
        Map<String, Map<String, String>> map = hfWebService.getSecHisCharaMap(userName, jsonObject.getString("ly"));

        Map<String, Map<String, Object>> resultMap = new HashMap<>();

        for (String str : map.keySet()) {

            Map<String, String> m = map.get(str);

            Map<String, Object> map1 = new HashMap<>();

            if (null != m.get("显示内容")) {

                String v = m.get("显示内容");

                List<String> l = new ArrayList<>();
                l.add(v);

                map1.put("显示内容", l);

            } else {

                map1.putAll(m);


            }
            resultMap.put(str, map1);

        }

        //24.获取指定预报对象集合下的所有水库断面集合
        //对应方法：Map<HFSection, String> getAllReservoirSecMap(String userName, String schemeTypeStr, String basinName,List<String> foreObjNameList)
        //传入参数：用户名，方案类型名，流域名，预报对象名称集合
        //返回格式：主键是断面对象，值是对应的预报对象名

        Map<HFSection, String> mapSk = hfWebService.getAllReservoirSecMap(userName, jsonObject.getString("falx"), jsonObject.getString("ly"), foreObjNameVec);

        Map<String, Object> skdd = new HashMap<>();

        for (HFSection hfSection : mapSk.keySet()) {

            skdd.put(hfSection.getName(), true);
        }

        //获取所有方案
        Map<String, String> fanMap = hfWebService.getAllModelNameList(userName);

        List<JSONObject> fanList = new ArrayList<>();

        for (String str : fanMap.keySet()) {

            JSONObject object = JSONObject.parseObject("{\"name\": \"" + str + "\",\"value\": \"" + fanMap.get(str) + "\"}");

            fanList.add(object);

        }

        Message message = new Message().ok(666, "初始化成功");
        //根据流域获取雨量数据
        if (MapUtil.isNotEmpty(fanMap)) {

            jsonObject.put("fanAn", fanList.get(0).getString("name"));

            //判断获取的是预报还是实测
            String forecastMeasurement = jsonObject.getString("type");

            Message me;

//            if ((boolean) initMap.get("是否实时预报")) {
//                me = getRainfallBySource(jsonObject);
//            } else {
//                me = getRainfallByLy(jsonObject);
//            }

//            message.addData("rainData", me.getData());
        }

        List<Map<String, String>> sectionList = hfWebService.getAllSectionLatestInfo(userName);

        Map<String, Map<String, String>> sectionLatestInfo = new HashMap<>();

        for (Map<String, String> map1 : sectionList) {
            sectionLatestInfo.put(map1.get("SectionName"), map1);
        }


        return message
                .addData("initObj", nameMap)
                .addData("radio", list)
                .addData("state", resultMap)
                .addData("skdd", skdd)
                .addData("fanAn", fanList)
                .addData("sectionLatestInfo", sectionLatestInfo)
                .addData("buttonShow", initMap);

    }

    //
    public static Message getHistoricalData(JSONObject jsonObject) {

        //获取断面历史数据(用户名，所选流域名，断面所属预报对象名，断面名称)
        Map<String, Map<String, Object>> map = hfWebService.getHisDataMapBySectionName(jsonObject.getString("userName"), jsonObject.getString("ly"), jsonObject.getString("dx"), jsonObject.getString("name"));
        //将相同时间数据组装
        Map<String, JSONObject> v = new HashMap<>();

        List<JSONObject> tableHeader = new LinkedList<>();
        String userName = jsonObject.getString("userName");
        RSTime.RSTimeType rsTimeType = getTimeKey(userName);

        //时间key

        String typeFlag = typeMap.get("时间");


        tableHeader.add(JSONObject.parseObject("{prop:\"" + TIME_STYLE + "\",label:\"" + typeFlag + "\"}"));

        //组装表头
        for (String key : map.keySet()) {

            Map<String, Object> caMap = map.get(key);

            JSONObject j = new JSONObject();
            j.put("prop", key);
            j.put("showName", key + "(" + caMap.get("unit") + ")");
            j.put("label", key + "(" + caMap.get("unit") + ")");
            j.put("edit", caMap.get("editable"));
            j.put("type", caMap.get("type"));
            j.put("unit", caMap.get("unit"));
            j.put("serieColor", caMap.get("serieColor"));
            tableHeader.add(j);

            if (null != caMap.get("data")) {

                Map<Calendar, String> val = (Map<Calendar, String>) caMap.get("data");

                for (Calendar calendar : val.keySet()) {
                    //时间
                    String time = TimeUtil.CalendarToStringByFormat(calendar, "yyyy-MM-dd HH:mm:ss");

                    String value = val.get(calendar);

                    JSONObject js = new JSONObject();

                    js.put(TIME_STYLE, time);

                    long stamp = DateUtil.parse(time, "yyyy-MM-dd HH:mm:ss").getTime();

                    js.put("stamp", stamp);

                    js.put(key, value);

                    if (null == v.get(time)) {
                        v.put(time, js);
                    } else {
                        JSONObject js1 = v.get(time);
                        js1.putAll(js);
                        v.put(time, js1);
                    }
                }

            }


        }
//
//
        List<JSONObject> tableData = new ArrayList<>();

        for (String key : v.keySet()) {
            tableData.add(v.get(key));
        }

        tableData = tableData.stream().sorted(Comparator.comparing(x -> DateUtil.parse(x.getString(TIME_STYLE), "yyyy-MM-dd HH:mm:ss").getTime())).collect(Collectors.toList());

        //13.获取指定显示历史默认长度
        //对应方法：Integer getShowHisLength(String userName)
        //传入参数：用户名
        //返回格式：显示历史长度。
        Integer num = hfWebService.getShowHisLength(jsonObject.getString("userName"));

        return new Message().ok(666, "success").addData("tableData", tableData).addData("tableHeader", tableHeader).addData("hisNum", num);
    }


    public static Message updateHistoricalData(JSONObject params) {

        List<JSONObject> list = JSONObject.parseArray(JSON.toJSONString(params.getJSONArray("data")), JSONObject.class);

        //流域名称
        String ly = params.getString("ly");
        //断面名称
        String name = params.getString("name");
        //对象名称
        String dx = params.getString("dx");

        //时间标志位
        String timeKey = typeMap.get("时间");

        List<Map<String, Object>> mapList = list.stream().map(x -> {


                    Map<String, Object> map = new HashMap<>();

                    Iterator iter = x.entrySet().iterator();

                    while (iter.hasNext()) {

                        Map.Entry entry = (Map.Entry) iter.next();

                        String key = entry.getKey().toString();

                        if (!StringUtils.equalsIgnoreCase(key, TIME_STYLE) && !StringUtils.equalsIgnoreCase(key, "stamp")) {

                            Double value = x.getDouble(key);

                            map.put(key, value);
                        }

                        //时间转Calendar
                        if (StringUtils.equalsIgnoreCase(key, TIME_STYLE)) {

                            Calendar time = TimeUtil.sectionName(x.getString(TIME_STYLE), DateFormatter.SECOND_FORMATTER);

                            map.put(timeKey, time);
                        }

                    }

                    return map;
                }
        ).collect(Collectors.toList());

        hfWebService.modifySectionHisData(params.getString("userName"), ly, dx, name, mapList);

        //页面功能：获取某个流域下所有断面历史流量的最大最小值
        Map<String, Map<String, String>> map = hfWebService.getSecHisCharaMap(params.getString("userName"), ly);

        Map<String, Map<String, Object>> resultMap = new HashMap<>();

        for (String str : map.keySet()) {

            Map<String, String> m = map.get(str);

            Map<String, Object> map1 = new HashMap<>();

            if (null != m.get("显示内容")) {

                String v = m.get("显示内容");

                List<String> l = new ArrayList<>();
                l.add(v);

                map1.put("显示内容", l);

            } else {

                map1.putAll(m);


            }
            resultMap.put(str, map1);

        }

        //获取修改后的数据
        Message message = getHistoricalData(params);
        message.addData("result", resultMap);

        return message;
    }


    public static Message floodCalculation(JSONObject params, boolean flag) {

        //用户名
        String userName = params.getString("userName");

        //预报对象名
        List<String> foreObjNameVec = JSONObject.parseArray(params.getString("ybdx"), String.class);

        //流域名
        String ly = params.getString("ly");

        //方案类型
        String falx = params.getString("falx");

        boolean isSimu = null == params.getBoolean("isSimu") ? false : params.getBoolean("isSimu");

        if (flag) {
            hfWebService.forecast(userName, isSimu);
        }

        //获取指定断面的模型计算结果的统计值
        //对应方法：Map<String, Map<String, String>> getSecCharaMap(String userName, String basinName, String foreObjName,String sectionName, int type)
        //传入参数：用户名，流域名，预报对象名，断面名，序列类型（0:不考虑降雨,1:倾向值,2:上限值,3:下限值）
        //返回格式：两层map，外层map的主键是模型名称，内层map的主键是统计值名称（最大值，最小值），内层map的值是统计值

        Map<Integer, Map<String, Map<String, Object>>> result = new HashMap<>();

        //根据预报对象获取断面名
        foreObjNameVec.forEach(x -> {

            //获取断面
            List<HFSection> l = hfWebService.getAllSectionByForeObj(falx, ly, x);

            l.forEach(k -> {
                //Map<String, Map<String, String>> getSecCharaMap(String userName, String basinName, String foreObjName,String sectionName,boolean isFirstSec, int type)
                //传入参数：用户名，流域名，预报对象名，断面名，是否是龙头断面，序列类型（0:不考虑降雨,1:倾向值,2:上限值,3:下限值）
                //返回格式：两层map，外层map的主键是模型名称，内层map的主键是统计值名称（最大值，最小值），内层map的值是统计值

                boolean flagGer = k.getSecClsType().equals(EnumConstant.HFSecClsType.firstSection) ? true : false;

                Map<Integer, Map<String, Map<String, String>>> map = hfWebService.getSecCharaMap(userName, ly, x, k.getName(), flagGer);

                for (Integer integer : map.keySet()) {

                    Map<String, Map<String, String>> intMap = map.get(integer);

                    List<String> list = new ArrayList<>();
                    for (String str : intMap.keySet()) {

                        Map<String, String> strMap = intMap.get(str);

                        String value = strMap.get("显示内容");

                        if (intMap.size() == 1) {
                            list.add(value);
                        } else {
                            list.add(str + ":" + value);
                        }

                    }

                    Map<String, Object> resultMap = new HashMap<>();

                    resultMap.put("显示内容", list);

                    if (null == result.get(integer)) {
                        Map<String, Map<String, Object>> map1 = new HashMap<>();
                        map1.put(k.getName(), resultMap);
                        result.put(integer, map1);

                    } else {
                        Map<String, Map<String, Object>> map1 = result.get(integer);
                        map1.put(k.getName(), resultMap);
                        result.put(integer, map1);
                    }

                }


            });


        });

        return jisuan(foreObjNameVec, ly, falx, userName);

    }

    /**
     * 重庆大唐独立会商页专用实时计算入口。
     * 原 floodCalculation 在 forecast 后会读取一次断面统计，但该中间结果未参与返回，
     * 随后 jisuan 又会完整读取一次；这里保持最终返回完全一致，只执行一次统计读取。
     */
    public static Message floodCalculationForConsultation(JSONObject params) {
        String userName = params.getString("userName");
        List<String> foreObjNameVec = JSONObject.parseArray(params.getString("ybdx"), String.class);
        String ly = params.getString("ly");
        String falx = params.getString("falx");
        boolean isSimu = params.getBoolean("isSimu") != null && params.getBoolean("isSimu");

        hfWebService.forecast(userName, isSimu);
        return jisuan(foreObjNameVec, ly, falx, userName);
    }


    /**
     * 获取预报计算
     *
     * @param foreObjNameVec 预报对象名
     * @param ly             流域
     * @param falx           方案类型
     * @return
     */
    public static Message jisuan(List<String> foreObjNameVec, String ly, String falx, String userName) {
        //获取指定断面的模型计算结果的统计值
        //对应方法：Map<String, Map<String, String>> getSecCharaMap(String userName, String basinName, String foreObjName,String sectionName, int type)
        //传入参数：用户名，流域名，预报对象名，断面名，序列类型（0:不考虑降雨,1:倾向值,2:上限值,3:下限值）
        //返回格式：两层map，外层map的主键是模型名称，内层map的主键是统计值名称（最大值，最小值），内层map的值是统计值

        Map<Integer, Map<String, Map<String, Object>>> result = new HashMap<>();

        //根据预报对象获取断面名
        foreObjNameVec.forEach(x -> {

            //获取断面
            List<HFSection> l = hfWebService.getAllSectionByForeObj(falx, ly, x);

            l.forEach(k -> {
                //Map<String, Map<String, String>> getSecCharaMap(String userName, String basinName, String foreObjName,String sectionName,boolean isFirstSec, int type)
                //传入参数：用户名，流域名，预报对象名，断面名，是否是龙头断面，序列类型（0:不考虑降雨,1:倾向值,2:上限值,3:下限值）
                //返回格式：两层map，外层map的主键是模型名称，内层map的主键是统计值名称（最大值，最小值），内层map的值是统计值

                boolean flagGer = k.getSecClsType().equals(EnumConstant.HFSecClsType.firstSection) ? true : false;

                Map<Integer, Map<String, Map<String, String>>> map = hfWebService.getSecCharaMap(userName, ly, x, k.getName(), flagGer);

                for (Integer integer : map.keySet()) {

                    Map<String, Map<String, String>> intMap = map.get(integer);

                    List<String> list = new ArrayList<>();
                    for (String str : intMap.keySet()) {

                        Map<String, String> strMap = intMap.get(str);

                        String value = strMap.get("显示内容");

                        if (intMap.size() == 1) {
                            list.add(value);
                        } else {
                            list.add(str + "-" + value);
                        }

                    }

                    Map<String, Object> resultMap = new HashMap<>();

                    resultMap.put("显示内容", list);

                    if (null == result.get(integer)) {
                        Map<String, Map<String, Object>> map1 = new HashMap<>();
                        map1.put(k.getName(), resultMap);
                        result.put(integer, map1);

                    } else {
                        Map<String, Map<String, Object>> map1 = result.get(integer);
                        map1.put(k.getName(), resultMap);
                        result.put(integer, map1);
                    }

                }


            });


        });


        return new Message().ok(666, "计算成功").addData("data", result);

    }


    /**
     * 获取时间类型
     *
     * @param userName
     * @return
     */
    private static RSTime.RSTimeType getTimeKey(String userName) {

        //获取当前时间类型
        HFScheme foundScheme = hfWebService.getSelectedScheme(userName);

        return foundScheme.getTimeType();
    }

    private static RSTime.RSTimeType getTimeKey(String userName, String schemeTypeName) {
        HFScheme foundScheme = hfWebService.getSelectedScheme(userName);
        if (foundScheme != null) {
            return foundScheme.getTimeType();
        }

        HFSchemeType schemeType = HFSchemeType.getSchemeTypeByName(schemeTypeName);
        if (schemeType == null) {
            throw new IllegalArgumentException("No selected forecast scheme for user and invalid falx: " + schemeTypeName);
        }
        return schemeType.getTimeType();
    }

    public static Message achievementDisplay(JSONObject params) throws Exception {
        return achievementDisplay(params, false);
    }

    // 多站预报结果复用单站组装逻辑时，必须在查询前跳过实测，避免依赖历史缓存。
    private static Message achievementDisplay(JSONObject params, boolean forecastOnly) throws Exception {


        //表格组件表头
        List tr1 = new ArrayList();
        List tr2 = new ArrayList();
        List tr3 = new ArrayList();
        //时间类型key
        String timeKey = typeMap.get("时间");
        tr1.add(timeKey);
        tr2.add(timeKey);
        tr3.add(timeKey);

        //ly:流域名称，dx：对象名称，name ：场站名称
        Map<String, Object> result = new HashMap<>();
        //流域名称
        String basinName = params.getString("ly");
        //预报对象名
        String foreObjName = params.getString("dx");
        //断面名
        String sectionName = params.getString("name");
        //用户名
        String userName = params.getString("userName");
        //置信区间
        String[] probArray = null;
        if (null == params.get("probArray")) {
            probArray = hfWebService.getProbArray(userName);
        } else {
            probArray = params.getJSONArray("probArray").toArray(new String[params.getJSONArray("probArray").size()]);
        }

        //序列类型（0:不考虑降雨,1:倾向值,2:上限值,3:下限值）
        String type = params.getString("type");

        RSTime.RSTimeType rsTimeType = getTimeKey(userName, params.getString("falx"));

        //接受模型方案
        List<String> modelS = null;
        if (null != params.getJSONArray("modelScheme")) {
            modelS = JSONArray.parseArray(params.getJSONArray("modelScheme").toJSONString(), String.class);
        }
        if (StringUtils.isBlank(type)) {
            type = SequenceType.SEQUENCE_TYPE1.getIndex() + "";  //默认不考虑降雨
        }
        Map<String, JSONObject> o = new HashMap<>();
        String finalType = type;
        List<JSONObject> tableHeader = new LinkedList<>();
        //时间第一列
        JSONObject no1 = new JSONObject();
        no1.put("prop", TIME_STYLE);
        no1.put("label", timeKey);
        tableHeader.add(no1);
        //二级表头
        List<JSONObject> secondHeader = new LinkedList<>();
        JSONObject first = new JSONObject();
        first.put("label", sectionName);
        List<Integer> typeList = Arrays.asList(finalType.split(",")).stream().map(x -> Integer.parseInt(x)).collect(Collectors.toList());
        boolean flag = false;
        //获取全局的断面,判断是都是龙头断面
        for (int i = 0; i < hfSectionList.size(); i++) {
            HFSection hfSection = hfSectionList.get(i);
            if (hfSection.getName().equals(sectionName)) {
                flag = hfSection.getSecClsType().equals(EnumConstant.HFSecClsType.firstSection) ? true : false;
            }
        }
        //获取实测值
        //对应方法：List<Map<String, Object>> getSecObservedListMap(String userName, String basinName, String foreObjName,String sectionName)
        //传入参数：用户名，流域名，预报对象名，断面名）
        //返回格式：主键分别为类型type、名称name以及数据data
        List<Map<String, Object>> hisList = forecastOnly ? Collections.emptyList()
                : hfWebService.getSecObservedListMap(userName, basinName, foreObjName, sectionName);
        //System.out.println(sectionName + flag);
        //(传入参数：用户名，流域名，预报对象名，模型方案名，断面名，序列类型（0:不考虑降雨,1:倾向值,2:上限值,3:下限值）
        Map<String, Map<String, Map<String, Object>>> secForecastMap = hfWebService.getSecForecastListMap(userName, basinName, foreObjName, sectionName, flag, typeList);

        List<Map<String, Object>> mapList = hfWebService.getSecProbForecastListMap(userName, foreObjName, sectionName, probArray);
        Map<String, Object> probMap = new LinkedHashMap<>();
        for (Map<String, Object> map : mapList) {
            String name = (String) map.get("confidence");
            Map<Calendar, String> upperList = (Map) map.get("upperBound");
            Map<Calendar, String> lowerList = (Map) map.get("lowerBound");
            List<JSONObject> upperBound = getDataByCalendar(upperList);
            List<JSONObject> lowerBound = getDataByCalendar(lowerList);
            Map<String, List<JSONObject>> valProbMap = new LinkedHashMap<>();
            valProbMap.put("upperBound", upperBound);
            valProbMap.put("lowerBound", lowerBound);
            probMap.put(name, valProbMap);
        }
        //44.获取指定断面的预报界面序列展示控制
        //对应方法：Map<String, Boolean> getSecShowConfig(String userName, String basinName, String foreObjName,String sectionName)
        //传入参数：用户名，流域名，预报对象名，断面名）
        //返回格式：主键是序列名称，值是是否默认展示
        Map<String, Boolean> showConfigMap = hfWebService.getSecShowConfig(userName, basinName, foreObjName, sectionName);
        //如果预测中没有水位数据。把实测中的水位数据删除。
        Set<String> secondSet = new LinkedHashSet<>();
        boolean waterFlag = false;
        //所有模型方案
        Set<String> modelScheme = new LinkedHashSet<>();
        for (String str : secForecastMap.keySet()) {
            Map<String, Map<String, Object>> sMap = secForecastMap.get(str);
            modelScheme.add(str);
            for (String keyName : sMap.keySet()) {
                String t = EnumConstant.HFForeResType.getForeResTypeDescription(EnumConstant.HFForeResType.getForeResType(keyName));
                secondSet.add(t);
                //判断是否存在水位 type:water
                Map<String, Object> re = sMap.get(keyName);
                String allType = (String) re.get("type");
                if (StringUtils.equalsIgnoreCase(allType, "water")) {
                    waterFlag = true;
                }
            }
        }
        //如果waterFlag=false 删除实测中的水位数据
        if (!waterFlag) {
            Iterator<Map<String, Object>> iterator = hisList.iterator();
            while (iterator.hasNext()) {
                Map<String, Object> m = iterator.next();
                String waterType = (String) m.get("type");
                if (StringUtils.equalsIgnoreCase(waterType, "water")) {
                    iterator.remove();
                }
            }
        }
        for (int i = 0; i < hisList.size(); i++) {
            Map<String, Object> map = hisList.get(i);
            //组装表头
            //外层
            JSONObject outSide = new JSONObject();
            outSide.put("label", map.get("name"));
            String prop = (String) map.get("name");
            //下一层
            JSONObject jsonObject = new JSONObject();
            jsonObject.put("type", map.get("type"));
            jsonObject.put("showName", map.get("showName"));
            jsonObject.put("prop", prop);
            jsonObject.put("label", map.get("unit"));
            jsonObject.put("edit", map.get("editable"));
            jsonObject.put("serieColor", map.get("serieColor"));
            outSide.put("children", CollUtil.newArrayList(jsonObject));
            secondHeader.add(outSide);
            //将数据先放入o（Map）用于过滤相同时间的数据
            Map<Calendar, String> dataMap = (Map) map.get("data");
            for (Calendar calendar : dataMap.keySet()) {
                //时间
                String time = DataTransferUtil.CalendarToString(calendar, rsTimeType, RSTime.RSTimeFormat.LINE);
                JSONObject jsonObject1 = new JSONObject();
                String v = dataMap.get(calendar);
                jsonObject1.put(prop, v);
                jsonObject1.put(TIME_STYLE, time);
                if (null != o.get(time)) {
                    JSONObject jsonObject2 = o.get(time);
                    jsonObject2.putAll(jsonObject1);
                } else {
                    o.put(time, jsonObject1);
                }
            }
            tr1.add(map.get("name"));
            tr2.add(map.get("unit"));
            tr3.add(map.get("unit"));
        }

        List<String> finalModelS = modelS;
        //[
        //  ["时间","实测流量",{"label":"面雨量","colspan":2},{"label":"预报校正流量","colspan":2},{"label":"计算出库","colspan":2},{"label":"计算水位","colspan":2},"最高水位","最低水位"],
        //  ["时间","m³/s","面雨量方案","遥测雨量方案","面雨量方案","遥测雨量方案","面雨量方案","遥测雨量方案","面雨量方案","遥测雨量方案",{"label":"m","colspan":2}],
        //  ["时间","m³/s","mm","mm","m³/s","m³/s","m³/s","m³/s","m","m","m","m"]
        //                    ]
        List<JSONObject> tableHeaderSecond = secondSet.stream().map(x -> {
            JSONObject jsonObject = new JSONObject();
            jsonObject.put("label", x);
            List<JSONObject> list = new LinkedList<>();
            for (String str : secForecastMap.keySet()) {
                //判断模型方案是否存在
                if (CollUtil.isNotEmpty(finalModelS) && !finalModelS.contains(str)) {
                    continue;
                }
                Map<String, Map<String, Object>> seMap = secForecastMap.get(str);
                for (String keyName : seMap.keySet()) {
                    String nameType = EnumConstant.HFForeResType.getForeResTypeDescription(EnumConstant.HFForeResType.getForeResType(keyName));
                    if (StringUtils.equalsIgnoreCase(nameType, x)) {
                        //外层表头
                        JSONObject outside = new JSONObject();
                        outside.put("label", str);
                        JSONObject object = new JSONObject();
                        //两河口-Forecast discharge(Avg)-新安江模型方案-m_FPAvgQCal
                        String prop = sectionName + "-" + nameType + "-" + str + "-" + keyName;
                        object.put("prop", prop);
                        object.put("label", seMap.get(keyName).get("unit"));
                        object.put("type", seMap.get(keyName).get("type"));
                        object.put("edit", seMap.get(keyName).get("editable"));
                        object.put("confirmInfo", seMap.get(keyName).get("confirmInfo"));
                        object.put("dispatch", seMap.get(keyName).get("dispatch"));
                        object.put("showName", seMap.get(keyName).get("showName"));
                        object.put("modelSchName", str);
                        object.put("serieColor", seMap.get(keyName).get("serieColor"));
                        outside.put("children", CollUtil.newArrayList(object));
                        list.add(outside);
                        //将表格数据存入o（Map）,用于过滤时间
                        Map<String, Object> vMap = seMap.get(keyName);
                        Map<Calendar, String> data = (Map) vMap.get("data");
                        for (Calendar calendar : data.keySet()) {
                            String v = data.get(calendar);
                            //时间
                            String time = DataTransferUtil.CalendarToString(calendar, rsTimeType, RSTime.RSTimeFormat.LINE);
                            //value
//                            Double value = hfDataPoint.getFirstValue();
                            JSONObject j = new JSONObject();
                            j.put(TIME_STYLE, time);
                            j.put(prop, v);
                            if (null == o.get(time)) {
                                o.put(time, j);
                            } else {
                                JSONObject js = o.get(time);
                                js.putAll(j);
                                o.put(time, js);
                            }
                        }
                        tr3.add(seMap.get(keyName).get("unit"));
                    }
                }

                tr2.add(str);
            }
            //当只有一个方案的时候，方案不显示
            if (MapUtil.isNotEmpty(secForecastMap) && secForecastMap.size() == 1) {
                jsonObject.putAll(list.get(0));
                jsonObject.put("label", x);
            } else {
                jsonObject.put("children", list);
            }
            tr1.add(JSONObject.parseObject("{\"label\": \"" + x + "\",\"colspan\": " + list.size() + "}"));
            return jsonObject;
        }).collect(Collectors.toList());
        secondHeader.addAll(tableHeaderSecond);
        //58.获取断面调度限制信息
        //对应方法：List<Map<String, Object>> getSecDispatchLimitedInfo(String userName, String foreObjName,
        //			String sectionName)
        //传入参数：用户名，预报对象名，断面名
        //返回格式：两层map，外层主键为模型名称，内层主键为预报序列名称，最内侧的主键为序列键，type为序列类型，data为数据序列
        List<Map<String, Object>> hfList = forecastOnly ? Collections.emptyList()
                : hfWebService.getSecDispatchLimitedInfo(userName, foreObjName, sectionName);
        for (Map<String, Object> map : hfList) {
            JSONObject tr = new JSONObject();
            String name = map.get("name").toString();
            tr.put("label", map.get("showName"));
            //将数据加入tableData
            HashMap<Calendar, String> hashMap = (HashMap<Calendar, String>) map.get("data");
            for (Calendar calendar : hashMap.keySet()) {
                String time = DataTransferUtil.CalendarToString(calendar, rsTimeType, RSTime.RSTimeFormat.LINE);
                String v = hashMap.get(calendar);
                JSONObject jsonObject = o.get(time);
                if (null == jsonObject) {
                    JSONObject val = JSONObject.parseObject("{\"" + name + "\": \"" + v + "\"}");
                    o.put(time, val);
                } else {
                    jsonObject.put(name, v);
                }
            }
            map.remove("data");
            JSONObject js = JSONObject.parseObject(JSONObject.toJSONString(map), JSONObject.class);
            js.put("prop", js.getString("name"));
            js.put("label", js.get("unit"));
            js.put("type", js.get("type"));
            js.put("edit", js.get("editable"));
            //不展示
            js.put("showCol", false);
            JSONArray array = new JSONArray();
            array.add(js);
            tr.put("children", array);
            secondHeader.add(tr);
        }

//        first.put("children", secondHeader);
//
//
//        tableHeader.add(first);

//        tableHeader.addAll(tableHeaderSecond);
        tableHeader.addAll(secondHeader);
        List<JSONObject> tableData = new ArrayList<>();
//        tableData = o.values().stream().sorted(Comparator.comparing(x -> DateUtil.parse(x.getString(TIME_STYLE), timeType))).collect(Collectors.toList());
        tableData = o.values().stream()
                .sorted(Comparator.comparing(x -> {
                    try {
                        return DataTransferUtil.stringToCalendar(x.getString(TIME_STYLE), rsTimeType, RSTime.RSTimeFormat.LINE);
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                    return null;
                }))
                .collect(Collectors.toList());
        result.put("tableHeader", tableHeader);
        List specialTableHeader = new ArrayList();
        specialTableHeader.add(tr1);
        specialTableHeader.add(tr2);
        specialTableHeader.add(tr3);
        result.put("specialTableHeader", specialTableHeader);
        result.put("tableData", tableData);

        JSONObject markArea = new JSONObject();
        JSONArray markAreaList = new JSONArray();


        if (ISMAJOR) {
            String plantid = flowSenids.getString(params.getString("name")).substring(0, 6);
            //获取时段开始结束,重大天气标识

            Calendar startDate = DataTransferUtil.stringToCalendar(tableData.get(0).getString("Time"), rsTimeType, RSTime.RSTimeFormat.LINE);

            Calendar endDate = DataTransferUtil.stringToCalendar(tableData.get(tableData.size() - 1).getString("Time"), rsTimeType, RSTime.RSTimeFormat.LINE);
            if (rsTimeType == RSTime.RSTimeType.RSHour) {
                startDate = TimeFunc.getPeriodEnd(5, startDate);
                endDate = TimeFunc.getPeriodBeg(5, TimeFunc.add(endDate, 5, -1));
            }
            //预报重大天气
            {
                //String sql = "select time,v from daydb where senid = " + plantid + "90 and time >= " + TimeFunc.toDbString(startDate) + " and time <= " + TimeFunc.toDbString(endDate);
                ResultSetInterface rs = DBSplitUtil.exeTimeDBSelSql("daydb", startDate.getTimeInMillis(), endDate.getTimeInMillis(), plantid + "90", "time,v");
                if (rs.getRowNum() > 0) {
                    String firstDeviationTime = null;
                    String lastDeviationTime = null;
                    for (int i = 0; i < rs.getRowNum(); i++) {

                        if (rs.getDouble(i, 1) == -1) {
                            if (firstDeviationTime == null) {
                                firstDeviationTime = DataTransferUtil.CalendarToString(rs.getDate(i, 0), rsTimeType, RSTime.RSTimeFormat.LINE);
                            }

                            lastDeviationTime = DataTransferUtil.CalendarToString(rs.getDate(i, 0), rsTimeType, RSTime.RSTimeFormat.LINE);
                        } else {
                            if (firstDeviationTime == null) continue;
                            try {
                                if (TimeFunc.getInterval(TimeFunc.parseDateTime(firstDeviationTime), TimeFunc.parseDateTime(lastDeviationTime), 5) >= 10) {
                                    JSONArray markAreaData = new JSONArray();
                                    markAreaList.add(markAreaData);
//                            markAreaData.add(JSON.parseObject("{itemStyle:{color:'red'},xAxis:'" + firstDeviationTime + "'}"));
                                    markAreaData.add(JSON.parseObject("{flag:-1,label:{position:\"insideBottom\",offset:[44,0]},name:\"低来水天气过程\",xAxis:'" + firstDeviationTime + "'}"));
                                    markAreaData.add(JSON.parseObject("{xAxis:'" + lastDeviationTime + "'}"));
                                }
                                firstDeviationTime = null;
                                lastDeviationTime = null;

                            } catch (Exception e) {
                            }
                        }

                    }
                    try {
                        if (firstDeviationTime != null) {
                            if (TimeFunc.getInterval(TimeFunc.parseDateTime(firstDeviationTime), TimeFunc.parseDateTime(lastDeviationTime), 5) >= 9) {
                                JSONArray markAreaData = new JSONArray();
                                markAreaList.add(markAreaData);
//                            markAreaData.add(JSON.parseObject("{itemStyle:{color:'red'},xAxis:'" + firstDeviationTime + "'}"));
                                markAreaData.add(JSON.parseObject("{flag:-1,label:{position:\"insideBottom\",offset:[44,0]},name:\"低来水天气过程\",xAxis:'" + firstDeviationTime + "'}"));
                                markAreaData.add(JSON.parseObject("{xAxis:'" + lastDeviationTime + "'}"));
                            }
                        }
                    } catch (Exception e) {
                    }
                }
            }
            //调度重大天气
            {
                //String sql = "select time,v from daydb where senid = " + plantid + "91 and time >= " + TimeFunc.toDbString(startDate) + " and time <= " + TimeFunc.toDbString(endDate);
                ResultSetInterface rs = DBSplitUtil.exeTimeDBSelSql("daydb", startDate.getTimeInMillis(), endDate.getTimeInMillis(), plantid + "91", "time,v");
                if (rs.getRowNum() > 0) {

                    String firstDeviationTime = null;
                    String lastDeviationTime = null;
                    for (int i = 0; i < rs.getRowNum(); i++) {

                        if (rs.getDouble(i, 1) == 1) {
                            if (firstDeviationTime == null) {
                                firstDeviationTime = DataTransferUtil.CalendarToString(rs.getDate(i, 0), rsTimeType, RSTime.RSTimeFormat.LINE);
                            }

                            lastDeviationTime = DataTransferUtil.CalendarToString(rs.getDate(i, 0), rsTimeType, RSTime.RSTimeFormat.LINE);
                        } else {
                            if (firstDeviationTime == null) continue;
                            try {
                                if (TimeFunc.getInterval(TimeFunc.parseDateTime(firstDeviationTime), TimeFunc.parseDateTime(lastDeviationTime), 5) >= 0) {
                                    JSONArray markAreaData = new JSONArray();
                                    markAreaList.add(markAreaData);
//                            markAreaData.add(JSON.parseObject("{itemStyle:{color:'red'},xAxis:'" + firstDeviationTime + "'}"));
                                    markAreaData.add(JSON.parseObject("{flag:1,label:{position:\"insideTop\",offset:[-37,0]},hbpc:1,name:\"涨水天气过程\",xAxis:'" + firstDeviationTime + "'}"));
                                    markAreaData.add(JSON.parseObject("{xAxis:'" + lastDeviationTime + "'}"));
                                }
                                firstDeviationTime = null;
                                lastDeviationTime = null;

                            } catch (Exception e) {
                            }
                        }

                    }
                    try {
                        if (firstDeviationTime != null) {
                            if (TimeFunc.getInterval(TimeFunc.parseDateTime(firstDeviationTime), TimeFunc.parseDateTime(lastDeviationTime), 5) >= 1) {
                                JSONArray markAreaData = new JSONArray();
                                markAreaList.add(markAreaData);
//                            markAreaData.add(JSON.parseObject("{itemStyle:{color:'red'},xAxis:'" + firstDeviationTime + "'}"));
                                markAreaData.add(JSON.parseObject("{flag:1,label:{position:\"insideTop\",offset:[-37,0]},hbpc:1,name:\"涨水天气过程\",xAxis:'" + firstDeviationTime + "'}"));
                                markAreaData.add(JSON.parseObject("{xAxis:'" + lastDeviationTime + "'}"));
                            }
                        }
                    } catch (Exception e) {
                    }
                }

            }

            if (markAreaList.size() > 0) {
                markArea.put("data", markAreaList);
                markArea.put("silent", true);
                result.put("markArea", markArea);
            }
        }
        //39.获取单个断面的水库调度设置信息
        //对应方法：Map<String, String> getSecDispatchSettingMap(String userName, String foreObjName, String secName)
        //传入参数：用户名，预报对象名，断面名
        //返回格式：map集合，主键是调洪演算，值是对应的数据

        //map=>水库调度设置信息
//        Map<String, String> singleSecMap = hfWebService.getSecDispatchSettingMap(userName, foreObjName, sectionName);

        //所有置信区间
        String[] strArr = hfWebService.getProbArray(userName);

        return new Message().ok(666, "success")
                .addData("data", result)
                .addData("modelScheme", modelScheme)
                //.addData("singleSecMap", singleSecMap)
                .addData("confidenceInterval", strArr)
                .addData("probForecast", probMap)
                .addData("showConfigMap", showConfigMap);
    }

    public static Message achievementDisplayAll(JSONObject params) throws Exception {
        String userName = params.getString("userName");
        if (StringUtils.isBlank(userName) || hfWebService.forecastMap.get(userName) == null) {
            return new Message().error(400, "当前用户没有预报会话，请先完成初始化和预报计算");
        }
        try {
            return achievementDisplayAllInternal(params);
        } catch (NullPointerException ex) {
            org.slf4j.LoggerFactory.getLogger(FloodResults.class).error(
                    "多站预报成果读取失败，userName={}", userName, ex);
            return new Message().error(500,
                    "多站预报成果读取失败：会话或成果数据不完整，请确认同一用户已依次成功调用"
                            + "flood_initReadConditions、flood_init、flood_calculation；若已完成，请检查后台异常日志");
        }
    }

    private static Message achievementDisplayAllInternal(JSONObject params) throws Exception {

        //表格组件表头
        List tr1 = new ArrayList();
        List tr2 = new ArrayList();
        List tr3 = new ArrayList();
        //时间类型key
        String timeKey = typeMap.get("时间");
        tr1.add(timeKey);
        tr2.add(timeKey);
        tr3.add(timeKey);

        //ly:流域名称，dx：对象名称，name ：场站名称
        Map<String, Object> result = new HashMap<>();
        //流域名称
        String basinName = params.getString("ly");
        //预报对象名
        String foreObjName = params.getString("dx");
        // 雅砻江项目批量查询兼容：固定前端将“预报电站”作为分组名称传入 dx，
        // 但供应商接口要求 dx 必须是真实预报对象名。现场存在两种方案结构：
        // 1. 每个电站分别配置为 foreObj/outSection；2. 一个总 foreObj 下配置多个 interSection。
        // 下方按当前方案拓扑自动反查每个断面所属的真实 foreObj，其他项目的真实 dx 不受影响。
        boolean forecastStationGroup = "预报电站".equals(foreObjName);
        //用户名
        String userName = params.getString("userName");
        String requestedFlowType = StringUtils.trim(params.getString("flowType"));
        boolean forecastOnlyInflow = StringUtils.isBlank(requestedFlowType)
                || "入库流量".equals(requestedFlowType);
        boolean skipObserved = forecastOnlyInflow || NATURAL_FLOW_TYPE.equals(requestedFlowType)
                || INTERVAL_FLOW_TYPE.equals(requestedFlowType);
        // 与区间流量、天然流量使用同一个起报边界；前延展示时段不是预报成果。
        HFRunConSet inflowRunConSet = forecastOnlyInflow ? hfWebService.getRunconset(userName) : null;
        Calendar inflowForecastBeginTime = inflowRunConSet == null
                ? null : inflowRunConSet.getForeBTime();
        long inflowForecastBeginMillis = inflowForecastBeginTime == null
                ? Long.MAX_VALUE : inflowForecastBeginTime.getTimeInMillis();
        Map<String, Set<String>> observedPropsByStation = new LinkedHashMap<>();

        // 【新增】兼容 name 传入字符串或数组，统一转为 List 进行遍历
        List<String> sectionNames = new ArrayList<>();
        if (params.get("name") instanceof JSONArray) {
            JSONArray nameArray = params.getJSONArray("name");
            for (int i = 0; i < nameArray.size(); i++) {
                sectionNames.add(nameArray.getString(i));
            }
        } else {
            sectionNames.add(params.getString("name"));
        }

        //置信区间
        String[] probArray = null;
        if (null == params.get("probArray")) {
            probArray = hfWebService.getProbArray(userName);
        } else {
            probArray = params.getJSONArray("probArray").toArray(new String[params.getJSONArray("probArray").size()]);
        }

        //序列类型（0:不考虑降雨,1:倾向值,2:上限值,3:下限值）
        String type = params.getString("type");

        RSTime.RSTimeType rsTimeType = getTimeKey(userName);

        //接受模型方案
        List<String> modelS = null;
        if (null != params.getJSONArray("modelScheme")) {
            modelS = JSONArray.parseArray(params.getJSONArray("modelScheme").toJSONString(), String.class);
        }
        if (StringUtils.isBlank(type)) {
            type = SequenceType.SEQUENCE_TYPE1.getIndex() + "";  //默认不考虑降雨
        }
        Map<String, JSONObject> o = new HashMap<>(); // 存合并后的表格数据，外提
        String finalType = type;
        List<JSONObject> tableHeader = new LinkedList<>();
        //时间第一列
        JSONObject no1 = new JSONObject();
        no1.put("prop", TIME_STYLE);
        no1.put("label", timeKey);
        tableHeader.add(no1);

        //二级表头集合，外提
        List<JSONObject> secondHeader = new LinkedList<>();
        List<Integer> typeList = Arrays.asList(finalType.split(",")).stream().map(x -> Integer.parseInt(x)).collect(Collectors.toList());

        // 【新增】外提的全局配置收集集合，用于合并多站点配置
        Set<String> globalModelScheme = new LinkedHashSet<>();
        Map<String, Object> globalProbMap = new LinkedHashMap<>();
        Map<String, Boolean> globalShowConfigMap = new LinkedHashMap<>();

        // 虚拟分组名不能直接传给供应商接口；一次性解析断面与真实预报对象的对应关系。
        // 未找到映射时仍保留原来的“断面名即预报对象名”行为，避免扩大兼容范围。
        Map<String, String> sectionForeObjMap = forecastStationGroup
                ? resolveSectionForeObjMap(basinName, sectionNames)
                : Collections.emptyMap();

        // 【新增核心循环】遍历所有传入的站点断面
        for (String sectionName : sectionNames) {
            String currentForeObjName = forecastStationGroup
                    ? sectionForeObjMap.getOrDefault(sectionName, sectionName)
                    : foreObjName;
            boolean flag = false;
            //获取全局的断面,判断是都是龙头断面
            for (int i = 0; i < hfSectionList.size(); i++) {
                HFSection hfSection = hfSectionList.get(i);
                if (hfSection.getName().equals(sectionName)) {
                    flag = hfSection.getSecClsType().equals(EnumConstant.HFSecClsType.firstSection) ? true : false;
                }
            }

            //获取实测值
            List<Map<String, Object>> hisList = skipObserved ? Collections.emptyList()
                    : hfWebService.getSecObservedListMap(userName, basinName, currentForeObjName, sectionName);
            if (forecastOnlyInflow) {
                Set<String> observedProps = new LinkedHashSet<>();
                for (Map<String, Object> observed : hisList) {
                    Object name = observed.get("name");
                    if (name != null) {
                        observedProps.add(String.valueOf(name));
                    }
                }
                observedPropsByStation.put(sectionName, observedProps);
                hisList = Collections.emptyList();
            }

            //获取预测值
            Map<String, Map<String, Map<String, Object>>> secForecastMap = hfWebService.getSecForecastListMap(userName, basinName, currentForeObjName, sectionName, flag, typeList);
            if (secForecastMap == null || secForecastMap.isEmpty()) {
                return new Message().error(400, sectionName
                        + "没有可读取的预报成果，请先以同一用户完成flood_init和flood_calculation");
            }

            //获取置信区间并合并到全局变量
            List<Map<String, Object>> mapList = hfWebService.getSecProbForecastListMap(userName, currentForeObjName, sectionName, probArray);
            for (Map<String, Object> map : mapList) {
                // 【修改】加入站点前缀防覆盖
                String name = sectionName + "-" + map.get("confidence");
                Map<Calendar, String> upperList = (Map) map.get("upperBound");
                Map<Calendar, String> lowerList = (Map) map.get("lowerBound");
                List<JSONObject> upperBound = getDataByCalendar(upperList);
                List<JSONObject> lowerBound = getDataByCalendar(lowerList);
                Map<String, List<JSONObject>> valProbMap = new LinkedHashMap<>();
                valProbMap.put("upperBound", upperBound);
                valProbMap.put("lowerBound", lowerBound);
                globalProbMap.put(name, valProbMap);
            }

            //获取控制配置并合并到全局变量
            Map<String, Boolean> showConfigMap = hfWebService.getSecShowConfig(userName, basinName, currentForeObjName, sectionName);
            if (showConfigMap != null) {
                for (Map.Entry<String, Boolean> entry : showConfigMap.entrySet()) {
                    if (forecastOnlyInflow
                            && observedPropsByStation.get(sectionName).contains(entry.getKey())) {
                        continue;
                    }
                    // 【修改】加入站点前缀防覆盖
                    globalShowConfigMap.put(sectionName + "-" + entry.getKey(), entry.getValue());
                }
            }

            Set<String> secondSet = new LinkedHashSet<>();
            boolean waterFlag = false;
            for (String str : secForecastMap.keySet()) {
                Map<String, Map<String, Object>> sMap = secForecastMap.get(str);
                globalModelScheme.add(str);
                for (String keyName : sMap.keySet()) {
                    String t = EnumConstant.HFForeResType.getForeResTypeDescription(EnumConstant.HFForeResType.getForeResType(keyName));
                    secondSet.add(t);
                    //判断是否存在水位 type:water
                    Map<String, Object> re = sMap.get(keyName);
                    String allType = (String) re.get("type");
                    if (StringUtils.equalsIgnoreCase(allType, "water")) {
                        waterFlag = true;
                    }
                }
            }

            //如果waterFlag=false 删除实测中的水位数据
            if (!waterFlag) {
                Iterator<Map<String, Object>> iterator = hisList.iterator();
                while (iterator.hasNext()) {
                    Map<String, Object> m = iterator.next();
                    String waterType = (String) m.get("type");
                    if (StringUtils.equalsIgnoreCase(waterType, "water")) {
                        iterator.remove();
                    }
                }
            }

            for (int i = 0; i < hisList.size(); i++) {
                Map<String, Object> map = hisList.get(i);
                //组装表头外层
                JSONObject outSide = new JSONObject();
                // 【修改】给表头label加上站点名便于在UI上区分，例如"瀑布沟-实测流量"
                outSide.put("label", sectionName + "-" + map.get("name"));
                // 【修改】极为关键：prop必须加上站点前缀，否则多站点的相同类型数据（如水位）在遍历时会互相覆盖！
                String prop = sectionName + "-" + map.get("name");

                //下一层
                JSONObject jsonObject = new JSONObject();
                jsonObject.put("type", map.get("type"));
                jsonObject.put("showName", map.get("showName"));
                jsonObject.put("prop", prop);
                jsonObject.put("label", map.get("unit"));
                jsonObject.put("edit", map.get("editable"));
                jsonObject.put("serieColor", map.get("serieColor"));
                outSide.put("children", CollUtil.newArrayList(jsonObject));
                secondHeader.add(outSide);

                //将数据先放入o（Map）用于过滤相同时间的数据
                Map<Calendar, String> dataMap = (Map) map.get("data");
                for (Calendar calendar : dataMap.keySet()) {
                    String time = DataTransferUtil.CalendarToString(calendar, rsTimeType, RSTime.RSTimeFormat.LINE);
                    JSONObject jsonObject1 = new JSONObject();
                    String v = dataMap.get(calendar);
                    jsonObject1.put(prop, v);
                    jsonObject1.put(TIME_STYLE, time);
                    if (null != o.get(time)) {
                        JSONObject jsonObject2 = o.get(time);
                        jsonObject2.putAll(jsonObject1);
                    } else {
                        o.put(time, jsonObject1);
                    }
                }
                // 【修改】特殊表头也增加站点前缀
                tr1.add(sectionName + "-" + map.get("name"));
                tr2.add(map.get("unit"));
                tr3.add(map.get("unit"));
            }

            List<String> finalModelS = modelS;
            List<JSONObject> tableHeaderSecond = secondSet.stream().map(x -> {
                JSONObject jsonObject = new JSONObject();
                jsonObject.put("label", x);
                List<JSONObject> list = new LinkedList<>();
                for (String str : secForecastMap.keySet()) {
                    if (CollUtil.isNotEmpty(finalModelS) && !finalModelS.contains(str)) {
                        continue;
                    }
                    Map<String, Map<String, Object>> seMap = secForecastMap.get(str);
                    for (String keyName : seMap.keySet()) {
                        String nameType = EnumConstant.HFForeResType.getForeResTypeDescription(EnumConstant.HFForeResType.getForeResType(keyName));
                        if (StringUtils.equalsIgnoreCase(nameType, x)) {
                            //外层表头
                            JSONObject outside = new JSONObject();
                            outside.put("label", str);
                            JSONObject object = new JSONObject();
                            // 预报数据的prop原版就已经加上了sectionName，这里无需修改，天然安全
                            String prop = sectionName + "-" + nameType + "-" + str + "-" + keyName;
                            object.put("prop", prop);
                            object.put("label", seMap.get(keyName).get("unit"));
                            object.put("type", seMap.get(keyName).get("type"));
                            object.put("edit", seMap.get(keyName).get("editable"));
                            object.put("confirmInfo", seMap.get(keyName).get("confirmInfo"));
                            object.put("dispatch", seMap.get(keyName).get("dispatch"));
                            object.put("showName", seMap.get(keyName).get("showName"));
                            object.put("modelSchName", str);
                            object.put("dataSetName", keyName);
                            object.put("stationName", normalizeYalongNaturalFlowStation(sectionName));
                            object.put("serieColor", seMap.get(keyName).get("serieColor"));
                            outside.put("children", CollUtil.newArrayList(object));
                            list.add(outside);

                            //将表格数据存入o（Map）
                            Map<String, Object> vMap = seMap.get(keyName);
                            Map<Calendar, String> data = (Map) vMap.get("data");
                            for (Calendar calendar : data.keySet()) {
                                String v = data.get(calendar);
                                String time = DataTransferUtil.CalendarToString(calendar, rsTimeType, RSTime.RSTimeFormat.LINE);
                                JSONObject j = new JSONObject();
                                j.put(TIME_STYLE, time);
                                j.put(prop, v);
                                if (null == o.get(time)) {
                                    o.put(time, j);
                                } else {
                                    JSONObject js = o.get(time);
                                    js.putAll(j);
                                    o.put(time, js);
                                }
                            }
                            tr3.add(seMap.get(keyName).get("unit"));
                        }
                    }
                    tr2.add(str);
                }
                if (MapUtil.isNotEmpty(secForecastMap) && secForecastMap.size() == 1) {
                    jsonObject.putAll(list.get(0));
                    jsonObject.put("label", x);
                } else {
                    jsonObject.put("children", list);
                }
                tr1.add(JSONObject.parseObject("{\"label\": \"" + x + "\",\"colspan\": " + list.size() + "}"));
                return jsonObject;
            }).collect(Collectors.toList());
            secondHeader.addAll(tableHeaderSecond);

            //获取断面调度限制信息
            List<Map<String, Object>> hfList = forecastOnlyInflow
                    ? Collections.emptyList()
                    : hfWebService.getSecDispatchLimitedInfo(userName, currentForeObjName, sectionName);
            for (Map<String, Object> map : hfList) {
                JSONObject tr = new JSONObject();
                // 【修改】同样的，为防止多站点key冲突，限制信息也增加站点前缀
                String name = sectionName + "-" + map.get("name").toString();
                tr.put("label", map.get("showName"));
                HashMap<Calendar, String> hashMap = (HashMap<Calendar, String>) map.get("data");
                for (Calendar calendar : hashMap.keySet()) {
                    String time = DataTransferUtil.CalendarToString(calendar, rsTimeType, RSTime.RSTimeFormat.LINE);
                    String v = hashMap.get(calendar);
                    JSONObject jsonObject = o.get(time);
                    if (null == jsonObject) {
                        JSONObject val = JSONObject.parseObject("{\"" + name + "\": \"" + v + "\"}");
                        o.put(time, val);
                    } else {
                        jsonObject.put(name, v);
                    }
                }
                map.remove("data");
                JSONObject js = JSONObject.parseObject(JSONObject.toJSONString(map), JSONObject.class);
                js.put("prop", name); // 【修改】这里也要用加了前缀的name
                js.put("label", js.get("unit"));
                js.put("type", js.get("type"));
                js.put("edit", js.get("editable"));
                js.put("showCol", false);
                JSONArray array = new JSONArray();
                array.add(js);
                tr.put("children", array);
                secondHeader.add(tr);
            }
        } // 【新增核心循环】结束

        tableHeader.addAll(secondHeader);
        List<JSONObject> tableData = new ArrayList<>();
        tableData = o.values().stream()
                .sorted(Comparator.comparing(x -> {
                    try {
                        return DataTransferUtil.stringToCalendar(x.getString(TIME_STYLE), rsTimeType, RSTime.RSTimeFormat.LINE);
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                    return null;
                }))
                .collect(Collectors.toList());

        result.put("tableHeader", tableHeader);
        List specialTableHeader = new ArrayList();
        specialTableHeader.add(tr1);
        specialTableHeader.add(tr2);
        specialTableHeader.add(tr3);
        result.put("specialTableHeader", specialTableHeader);
        result.put("tableData", tableData);

        // 雅砻江两个跨中间预报对象的业务电站统一使用组合面雨量：
        // 杨房沟=(孟底沟段+杨房沟段)/2，锦西=(卡拉段+锦西段)/2。
        // 这里先改多站公共表，后续普通、区间流量和天然流量三种返回会共用同一雨量结果。
        List<String> compositeRainfallWarnings = applyYalongCompositeRainfall(
                userName, basinName, typeList, modelS, rsTimeType, result);
        if (CollUtil.isNotEmpty(compositeRainfallWarnings)) {
            result.put("warnings", compositeRainfallWarnings);
        }
        JSONObject markArea = new JSONObject();
        JSONArray markAreaList = new JSONArray();

        if (ISMAJOR) {
            // 【修改】重大天气标识也需要遍历各场站提取底色
            for (String secName : sectionNames) {
                String plantid = flowSenids.getString(secName).substring(0, 6);
                Calendar startDate = DataTransferUtil.stringToCalendar(tableData.get(0).getString("Time"), rsTimeType, RSTime.RSTimeFormat.LINE);
                Calendar endDate = DataTransferUtil.stringToCalendar(tableData.get(tableData.size() - 1).getString("Time"), rsTimeType, RSTime.RSTimeFormat.LINE);
                if (rsTimeType == RSTime.RSTimeType.RSHour) {
                    startDate = TimeFunc.getPeriodEnd(5, startDate);
                    endDate = TimeFunc.getPeriodBeg(5, TimeFunc.add(endDate, 5, -1));
                }

                //预报重大天气
                {
                    ResultSetInterface rs = DBSplitUtil.exeTimeDBSelSql("daydb", startDate.getTimeInMillis(), endDate.getTimeInMillis(), plantid + "90", "time,v");
                    if (rs.getRowNum() > 0) {
                        String firstDeviationTime = null;
                        String lastDeviationTime = null;
                        for (int i = 0; i < rs.getRowNum(); i++) {
                            if (rs.getDouble(i, 1) == -1) {
                                if (firstDeviationTime == null) {
                                    firstDeviationTime = DataTransferUtil.CalendarToString(rs.getDate(i, 0), rsTimeType, RSTime.RSTimeFormat.LINE);
                                }
                                lastDeviationTime = DataTransferUtil.CalendarToString(rs.getDate(i, 0), rsTimeType, RSTime.RSTimeFormat.LINE);
                            } else {
                                if (firstDeviationTime == null) continue;
                                try {
                                    if (TimeFunc.getInterval(TimeFunc.parseDateTime(firstDeviationTime), TimeFunc.parseDateTime(lastDeviationTime), 5) >= 10) {
                                        JSONArray markAreaData = new JSONArray();
                                        markAreaList.add(markAreaData);
                                        markAreaData.add(JSON.parseObject("{flag:-1,label:{position:\"insideBottom\",offset:[44,0]},name:\"低来水天气过程\",xAxis:'" + firstDeviationTime + "'}"));
                                        markAreaData.add(JSON.parseObject("{xAxis:'" + lastDeviationTime + "'}"));
                                    }
                                    firstDeviationTime = null;
                                    lastDeviationTime = null;
                                } catch (Exception e) {
                                }
                            }
                        }
                        try {
                            if (firstDeviationTime != null) {
                                if (TimeFunc.getInterval(TimeFunc.parseDateTime(firstDeviationTime), TimeFunc.parseDateTime(lastDeviationTime), 5) >= 9) {
                                    JSONArray markAreaData = new JSONArray();
                                    markAreaList.add(markAreaData);
                                    markAreaData.add(JSON.parseObject("{flag:-1,label:{position:\"insideBottom\",offset:[44,0]},name:\"低来水天气过程\",xAxis:'" + firstDeviationTime + "'}"));
                                    markAreaData.add(JSON.parseObject("{xAxis:'" + lastDeviationTime + "'}"));
                                }
                            }
                        } catch (Exception e) {
                        }
                    }
                }

                //调度重大天气
                {
                    ResultSetInterface rs = DBSplitUtil.exeTimeDBSelSql("daydb", startDate.getTimeInMillis(), endDate.getTimeInMillis(), plantid + "91", "time,v");
                    if (rs.getRowNum() > 0) {
                        String firstDeviationTime = null;
                        String lastDeviationTime = null;
                        for (int i = 0; i < rs.getRowNum(); i++) {
                            if (rs.getDouble(i, 1) == 1) {
                                if (firstDeviationTime == null) {
                                    firstDeviationTime = DataTransferUtil.CalendarToString(rs.getDate(i, 0), rsTimeType, RSTime.RSTimeFormat.LINE);
                                }
                                lastDeviationTime = DataTransferUtil.CalendarToString(rs.getDate(i, 0), rsTimeType, RSTime.RSTimeFormat.LINE);
                            } else {
                                if (firstDeviationTime == null) continue;
                                try {
                                    if (TimeFunc.getInterval(TimeFunc.parseDateTime(firstDeviationTime), TimeFunc.parseDateTime(lastDeviationTime), 5) >= 0) {
                                        JSONArray markAreaData = new JSONArray();
                                        markAreaList.add(markAreaData);
                                        markAreaData.add(JSON.parseObject("{flag:1,label:{position:\"insideTop\",offset:[-37,0]},hbpc:1,name:\"涨水天气过程\",xAxis:'" + firstDeviationTime + "'}"));
                                        markAreaData.add(JSON.parseObject("{xAxis:'" + lastDeviationTime + "'}"));
                                    }
                                    firstDeviationTime = null;
                                    lastDeviationTime = null;
                                } catch (Exception e) {
                                }
                            }
                        }
                        try {
                            if (firstDeviationTime != null) {
                                if (TimeFunc.getInterval(TimeFunc.parseDateTime(firstDeviationTime), TimeFunc.parseDateTime(lastDeviationTime), 5) >= 1) {
                                    JSONArray markAreaData = new JSONArray();
                                    markAreaList.add(markAreaData);
                                    markAreaData.add(JSON.parseObject("{flag:1,label:{position:\"insideTop\",offset:[-37,0]},hbpc:1,name:\"涨水天气过程\",xAxis:'" + firstDeviationTime + "'}"));
                                    markAreaData.add(JSON.parseObject("{xAxis:'" + lastDeviationTime + "'}"));
                                }
                            }
                        } catch (Exception e) {
                        }
                    }
                }
            } // 重大天气遍历结束

            if (markAreaList.size() > 0) {
                markArea.put("data", markAreaList);
                markArea.put("silent", true);
                result.put("markArea", markArea);
            }
        }

        //所有置信区间
        String[] strArr = hfWebService.getProbArray(userName);

        boolean naturalFlowRequested = NATURAL_FLOW_TYPE.equals(requestedFlowType);
        boolean intervalFlowRequested = INTERVAL_FLOW_TYPE.equals(requestedFlowType);
        boolean derivedFlowRequested = naturalFlowRequested || intervalFlowRequested;

        if (forecastOnlyInflow) {
            retainForecastRows(result.get("tableData"), inflowForecastBeginMillis);
            retainForecastProbabilityRows(globalProbMap, inflowForecastBeginMillis);
            if (inflowForecastBeginTime == null) {
                List<String> warnings = new ArrayList<>();
                appendStringWarnings(warnings, result.get("warnings"));
                warnings.add("未找到当前会话的预报起始时间，无法按起报时间返回入库流量成果");
                result.put("warnings", warnings);
            }
        }

        // 普通多站接口保留原来的双结构；派生流量模式只返回合并绘图表，
        // 避免再次附带六份完整单站结果造成响应体过大。
        Map<String, Map<String, Object>> stationResults = new LinkedHashMap<>();
        if (!derivedFlowRequested) {
            for (String sectionName : sectionNames) {
                String currentForeObjName = forecastStationGroup
                        ? sectionForeObjMap.getOrDefault(sectionName, sectionName)
                        : foreObjName;
                JSONObject stationParams = JSONObject.parseObject(params.toJSONString());
                stationParams.put("name", sectionName);
                stationParams.put("dx", currentForeObjName);
                Message stationMessage = achievementDisplay(stationParams, forecastOnlyInflow);
                Map<String, Object> stationResponse = new LinkedHashMap<>(stationMessage.getData());
                if (forecastOnlyInflow) {
                    removeNonForecastStationSeries(stationResponse,
                            observedPropsByStation.get(sectionName));
                }
                String normalizedStationName = normalizeYalongNaturalFlowStation(sectionName);
                Object stationResult = stationResponse.get("data");
                if (("杨房沟".equals(normalizedStationName) || "锦西".equals(normalizedStationName))
                        && stationResult instanceof Map) {
                    Map<String, Object> stationResultMap = (Map<String, Object>) stationResult;
                    List<String> stationRainWarnings = applyYalongCompositeRainfall(
                            userName, basinName, typeList, modelS, rsTimeType, stationResultMap);
                    if (CollUtil.isNotEmpty(stationRainWarnings)) {
                        List<String> mergedWarnings = new ArrayList<>();
                        appendStringWarnings(mergedWarnings, stationResultMap.get("warnings"));
                        appendStringWarnings(mergedWarnings, stationRainWarnings);
                        stationResultMap.put("warnings", mergedWarnings);
                    }
                }
                if (forecastOnlyInflow) {
                    Object stationData = stationResponse.get("data");
                    if (stationData instanceof Map) {
                        retainForecastRows(((Map<?, ?>) stationData).get("tableData"),
                                inflowForecastBeginMillis);
                    }
                    retainForecastProbabilityRows(stationResponse.get("probForecast"),
                            inflowForecastBeginMillis);
                }
                stationResults.put(sectionName, stationResponse);
            }
        }

        // 天然流量、区间流量模式直接替换原 data 中的绘图表，前端继续读取
        // data.tableData/tableHeader，避免相同时间序列重复占用响应体。
        if (naturalFlowRequested) {
            Map<String, Object> naturalFlowResult = buildYalongNaturalFlowResult(
                    userName, basinName, sectionNames, typeList, modelS, rsTimeType, result);
            replaceResultTableWithDerivedFlow(result, naturalFlowResult, NATURAL_FLOW_TYPE);
        } else if (intervalFlowRequested) {
            Map<String, Object> intervalFlowResult = buildYalongIntervalFlowResult(
                    userName, basinName, sectionNames, typeList, modelS, rsTimeType, result);
            replaceResultTableWithDerivedFlow(result, intervalFlowResult, INTERVAL_FLOW_TYPE);
        }

        Message response = new Message().ok(666, "success")
                .addData("data", result)
                .addData("modelScheme", globalModelScheme)
                .addData("confidenceInterval", strArr)
                .addData("probForecast", globalProbMap); // 【修改】放入了包含站名前缀的集合

        if (!derivedFlowRequested) {
            response.addData("showConfigMap", globalShowConfigMap) // 【修改】放入了包含站名前缀的集合
                    .addData("stationResults", stationResults);
        }

        return response;
    }

    /** 与派生流量一致：保留起报时刻及其后的数据点。无法解析的时间不作为预报数据返回。 */
    static void retainForecastRows(Object rawRows, long forecastBeginMillis) {
        if (!(rawRows instanceof List)) {
            return;
        }
        ((List<?>) rawRows).removeIf(rawRow -> {
            if (!(rawRow instanceof Map)) {
                return true;
            }
            Object rawTime = ((Map<?, ?>) rawRow).get(TIME_STYLE);
            if (rawTime == null) {
                return true;
            }
            try {
                return parseForecastRowTime(String.valueOf(rawTime)) < forecastBeginMillis;
            } catch (Exception e) {
                return true;
            }
        });
    }

    /** 供应商小时格式只有 yyyy-MM-dd HH，通用解析会丢失小时，必须显式指定格式。 */
    private static long parseForecastRowTime(String time) {
        String text = time.trim();
        if (text.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}")) {
            return DateUtil.parse(text, "yyyy-MM-dd HH").getTime();
        }
        return DateUtil.parse(text).getTime();
    }

    private static void retainForecastProbabilityRows(Object rawProbForecast,
                                                      long forecastBeginMillis) {
        if (!(rawProbForecast instanceof Map)) {
            return;
        }
        for (Object rawBounds : ((Map<?, ?>) rawProbForecast).values()) {
            if (!(rawBounds instanceof Map)) {
                continue;
            }
            for (Object rawRows : ((Map<?, ?>) rawBounds).values()) {
                if (!(rawRows instanceof List)) {
                    continue;
                }
                ((List<?>) rawRows).removeIf(rawRow -> {
                    if (!(rawRow instanceof Map)) {
                        return true;
                    }
                    Object rawTime = ((Map<?, ?>) rawRow).get(TIME_STYLE);
                    if (rawTime == null) {
                        return true;
                    }
                    try {
                        return parseForecastRowTime(String.valueOf(rawTime))
                                < forecastBeginMillis;
                    } catch (Exception e) {
                        return true;
                    }
                });
            }
        }
    }

    /** 默认入库流量仍保留单站双结构，绘图表仅保留预报序列。 */
    static void removeNonForecastStationSeries(
            Map<String, Object> stationResponse, Set<String> observedProps) {
        if (stationResponse == null || observedProps == null) {
            return;
        }
        Object rawData = stationResponse.get("data");
        if (!(rawData instanceof Map)) {
            return;
        }
        Map<String, Object> stationData = (Map<String, Object>) rawData;
        Object rawHeaders = stationData.get("tableHeader");
        Set<String> removedProps = new LinkedHashSet<>(observedProps);
        int removedObservedCount = 0;
        if (rawHeaders instanceof List) {
            List<?> headers = (List<?>) rawHeaders;
            int[] observedCount = {0};
            headers.removeIf(rawHeader -> {
                JSONObject header = toJsonObject(rawHeader);
                if (header == null) {
                    return false;
                }
                Object rawChildren = header.get("children");
                if (!(rawChildren instanceof List)) {
                    String prop = header.getString("prop");
                    if (observedProps.contains(prop)) {
                        observedCount[0]++;
                        return true;
                    }
                    return false;
                }
                for (Object rawChild : (List<?>) rawChildren) {
                    JSONObject child = toJsonObject(rawChild);
                    if (child != null) {
                        String prop = child.getString("prop");
                        if (observedProps.contains(prop)) {
                            observedCount[0]++;
                            return true;
                        }
                        if (Boolean.FALSE.equals(child.getBoolean("showCol"))) {
                            removedProps.add(prop);
                            return true;
                        }
                    }
                }
                return false;
            });
            removedObservedCount = observedCount[0];
        }
        Object rawRows = stationData.get("tableData");
        if (rawRows instanceof List) {
            for (Object rawRow : (List<?>) rawRows) {
                if (rawRow instanceof Map) {
                    for (String prop : removedProps) {
                        ((Map<?, ?>) rawRow).remove(prop);
                    }
                }
            }
        }
        Object rawSpecialHeaders = stationData.get("specialTableHeader");
        if (rawSpecialHeaders instanceof List) {
            for (Object rawLine : (List<?>) rawSpecialHeaders) {
                if (rawLine instanceof List) {
                    List<?> line = (List<?>) rawLine;
                    int count = Math.min(removedObservedCount, Math.max(0, line.size() - 1));
                    line.subList(1, 1 + count).clear();
                }
            }
        }
        Object rawShowConfig = stationResponse.get("showConfigMap");
        if (rawShowConfig instanceof Map) {
            Map<String, Boolean> filteredShowConfig = new LinkedHashMap<>((Map<String, Boolean>) rawShowConfig);
            for (String prop : removedProps) {
                filteredShowConfig.remove(prop);
            }
            stationResponse.put("showConfigMap", filteredShowConfig);
        }
    }

    private static void replaceResultTableWithDerivedFlow(
            Map<String, Object> result,
            Map<String, Object> derivedFlowResult,
            String flowType) {
        Object tableHeader = derivedFlowResult.get("tableHeader");
        Object tableData = derivedFlowResult.get("tableData");
        result.put("tableHeader", tableHeader);
        result.put("tableData", tableData);
        result.put("specialTableHeader", buildDerivedFlowSpecialTableHeader(tableHeader));
        result.put("flowType", flowType);
        List<String> warnings = new ArrayList<>();
        appendStringWarnings(warnings, result.get("warnings"));
        appendStringWarnings(warnings, derivedFlowResult.get("warnings"));
        result.put("warnings", warnings);
    }

    private static void appendStringWarnings(List<String> target, Object rawWarnings) {
        if (!(rawWarnings instanceof Collection)) {
            return;
        }
        for (Object warning : (Collection<?>) rawWarnings) {
            if (warning != null && !target.contains(String.valueOf(warning))) {
                target.add(String.valueOf(warning));
            }
        }
    }

    /**
     * 将杨房沟、锦西的原单段面雨量替换为业务大区间两段面雨量的算术平均值。
     * 修改的是多站接口公共 result 表，因此未指定 flowType、区间流量和天然流量三种模式口径一致。
     */
    private static List<String> applyYalongCompositeRainfall(
            String userName,
            String basinName,
            List<Integer> typeList,
            List<String> selectedModelSchemes,
            RSTime.RSTimeType rsTimeType,
            Map<String, Object> result) {
        List<String> warnings = new ArrayList<>();
        if (!"雅砻江流域".equals(basinName) || result == null) {
            return warnings;
        }

        Object rawHeaders = result.get("tableHeader");
        Object rawRows = result.get("tableData");
        if (!(rawHeaders instanceof List) || !(rawRows instanceof List)) {
            return warnings;
        }

        List<JSONObject> leafHeaders = new ArrayList<>();
        for (Object rawHeader : (List<?>) rawHeaders) {
            collectResultLeafHeaders(rawHeader, leafHeaders);
        }
        Set<String> targetStations = new LinkedHashSet<>();
        for (JSONObject header : leafHeaders) {
            if (!"rain".equals(header.getString("type"))) {
                continue;
            }
            String stationName = resultHeaderStationName(header);
            if ("杨房沟".equals(stationName) || "锦西".equals(stationName)) {
                targetStations.add(stationName);
            }
        }
        if (targetStations.isEmpty()) {
            return warnings;
        }

        Map<String, Map<String, Map<Long, BigDecimal>>> localRainfall = new LinkedHashMap<>();
        readYalongWholeRegionRainSeries(userName, basinName, typeList, selectedModelSchemes,
                targetStations, localRainfall, warnings);
        Map<String, Map<String, Map<Long, BigDecimal>>> compositeRainfall =
                YalongNaturalFlowCalculator.calculateBusinessRainfallAverages(localRainfall);

        for (JSONObject header : leafHeaders) {
            if (!"rain".equals(header.getString("type"))) {
                continue;
            }
            String stationName = resultHeaderStationName(header);
            if (!targetStations.contains(stationName)) {
                continue;
            }

            String prop = header.getString("prop");
            String modelScheme = header.getString("modelSchName");
            if (StringUtils.isBlank(modelScheme)) {
                modelScheme = header.getString("modelScheme");
            }
            String dataSetName = header.getString("dataSetName");
            if (StringUtils.isBlank(dataSetName) && StringUtils.isNotBlank(prop)) {
                int lastSeparator = prop.lastIndexOf('-');
                if (lastSeparator >= 0 && lastSeparator + 1 < prop.length()) {
                    dataSetName = prop.substring(lastSeparator + 1);
                }
            }

            Map<String, Map<Long, BigDecimal>> stationSeries = compositeRainfall.get(stationName);
            Map<Long, BigDecimal> values = stationSeries == null
                    ? null : stationSeries.get(naturalFlowSeriesKey(modelScheme, dataSetName));
            Map<String, String> formattedValues = new HashMap<>();
            if (values != null) {
                for (Map.Entry<Long, BigDecimal> valueEntry : values.entrySet()) {
                    Calendar time = Calendar.getInstance();
                    time.setTimeInMillis(valueEntry.getKey());
                    String timeText = DataTransferUtil.CalendarToString(
                            time, rsTimeType, RSTime.RSTimeFormat.LINE);
                    formattedValues.put(timeText,
                            DataTransferUtil.doubleFormat(valueEntry.getValue().doubleValue(), 1));
                }
            } else {
                String warning = stationName + "组合面雨量缺少完整分段数据："
                        + modelScheme + "/" + dataSetName;
                if (!warnings.contains(warning)) {
                    warnings.add(warning);
                }
            }

            for (Object rawRow : (List<?>) rawRows) {
                JSONObject row = toJsonObject(rawRow);
                if (row == null || StringUtils.isBlank(prop)) {
                    continue;
                }
                row.remove(prop);
                String compositeValue = formattedValues.get(row.getString(TIME_STYLE));
                if (compositeValue != null) {
                    row.put(prop, compositeValue);
                }
            }
        }
        return warnings;
    }

    private static String resultHeaderStationName(JSONObject header) {
        String stationName = normalizeYalongNaturalFlowStation(header.getString("stationName"));
        if (StringUtils.isNotBlank(stationName)) {
            return stationName;
        }
        String prop = header.getString("prop");
        if (StringUtils.isBlank(prop)) {
            return null;
        }
        int separatorIndex = prop.indexOf('-');
        String propStationName = separatorIndex > 0 ? prop.substring(0, separatorIndex) : prop;
        return normalizeYalongNaturalFlowStation(propStationName);
    }

    /** 仅替换两河口展示值；调用方须先算完天然流量，避免改变下游累计结果。 */
    private static void replaceLianghekouDerivedFlowWithInflow(
            Map<String, Map<String, Map<Long, BigDecimal>>> derivedByStation,
            String userName, String basinName, List<Integer> typeList,
            List<String> selectedModelSchemes,
            List<String> warnings) {
        HFRunConSet runConSet = hfWebService.getRunconset(userName);
        Calendar forecastBeginTime = runConSet == null ? null : runConSet.getForeBTime();
        long forecastBeginMillis = forecastBeginTime == null
                ? Long.MAX_VALUE : forecastBeginTime.getTimeInMillis();
        Map<String, Map<Long, BigDecimal>> inflow = new LinkedHashMap<>();
        HydroForecastObj forecastObj = hfWebService.forecastMap.get(userName);
        String foreObjName = resolveSectionForeObjMap(basinName, Collections.singletonList("两河口"))
                .getOrDefault("两河口", "两河口");
        if (forecastObj != null) {
            List<String> modelNames = hfWebService.getAllModelNameByForeObj(userName, foreObjName);
            if (modelNames != null) {
                for (String modelName : modelNames) {
                    if (CollUtil.isNotEmpty(selectedModelSchemes) && !selectedModelSchemes.contains(modelName)) {
                        continue;
                    }
                    for (Integer sequenceType : typeList) {
                        if (sequenceType == null) continue;
                        HFForeResCharaData charaData = forecastObj.getSingleTypeCharaData(
                                basinName, foreObjName, modelName, "两河口", sequenceType);
                        // 与供应商预报校正值同源，直接读成果；不依赖 isRCQCal 展示开关。
                        Map<Long, BigDecimal> values = lianghekouForecastInflowPoints(
                                charaData, forecastBeginMillis);
                        if (!values.isEmpty()) {
                            inflow.put(naturalFlowSeriesKey(modelName,
                                    wholeRegionFlowDataSetName(sequenceType)), values);
                        }
                    }
                }
            }
        }
        derivedByStation.put("两河口", inflow);
        if (inflow.isEmpty()) {
            warnings.add("两河口没有起报时刻及其后的预报校正入库流量数据");
        }
    }

    static Map<Long, BigDecimal> lianghekouForecastInflowPoints(
            HFForeResCharaData charaData, long forecastBeginMillis) {
        Map<Long, BigDecimal> values = new LinkedHashMap<>();
        List<HFDataPoint> points = charaData == null ? null : charaData.getFlowRCDpVec();
        if (points == null) return values;
        for (HFDataPoint point : points) {
            if (point == null || point.m_time == null
                    || point.m_time.getTimeInMillis() < forecastBeginMillis) continue;
            BigDecimal value = parseNaturalFlowValue(point.getFirstValue());
            if (value != null) values.put(point.m_time.getTimeInMillis(), value);
        }
        return values;
    }


    private static void collectResultLeafHeaders(Object rawHeader, List<JSONObject> leaves) {
        JSONObject header = toJsonObject(rawHeader);
        if (header == null) {
            return;
        }
        Object rawChildren = header.get("children");
        if (rawChildren instanceof List && !((List<?>) rawChildren).isEmpty()) {
            for (Object child : (List<?>) rawChildren) {
                collectResultLeafHeaders(child, leaves);
            }
            return;
        }
        leaves.add(header);
    }

    private static void readYalongWholeRegionRainSeries(
            String userName,
            String basinName,
            List<Integer> typeList,
            List<String> selectedModelSchemes,
            Set<String> targetStations,
            Map<String, Map<String, Map<Long, BigDecimal>>> rainfallSeriesByStation,
            List<String> warnings) {
        HydroForecastObj forecastObj = hfWebService.forecastMap.get(userName);
        if (forecastObj == null) {
            warnings.add("当前用户没有已初始化的预报计算会话，无法计算组合面雨量");
            return;
        }

        List<String> sourceStations = new ArrayList<>();
        if (targetStations.contains("杨房沟")) {
            sourceStations.add("孟底沟");
            sourceStations.add("杨房沟");
        }
        if (targetStations.contains("锦西")) {
            sourceStations.add("卡拉");
            sourceStations.add("锦西");
        }
        Map<String, String> foreObjMap = resolveSectionForeObjMap(basinName, sourceStations);
        for (String stationName : sourceStations) {
            String currentForeObjName = foreObjMap.getOrDefault(stationName, stationName);
            Map<String, Map<Long, BigDecimal>> stationSeries = new LinkedHashMap<>();
            try {
                List<String> modelSchemeNames = hfWebService.getAllModelNameByForeObj(
                        userName, currentForeObjName);
                if (modelSchemeNames == null) {
                    modelSchemeNames = Collections.emptyList();
                }
                for (String modelSchemeName : modelSchemeNames) {
                    if (CollUtil.isNotEmpty(selectedModelSchemes)
                            && !selectedModelSchemes.contains(modelSchemeName)) {
                        continue;
                    }
                    for (Integer sequenceType : typeList) {
                        if (sequenceType == null) {
                            continue;
                        }
                        HFForeResCharaData charaData = forecastObj.getSingleTypeCharaData(
                                basinName, currentForeObjName, modelSchemeName, stationName, sequenceType);
                        if (charaData == null || CollUtil.isEmpty(charaData.getRainDpVec())
                                || StringUtils.isBlank(charaData.getNameRP())) {
                            continue;
                        }

                        Map<Long, BigDecimal> values = new LinkedHashMap<>();
                        for (HFDataPoint dataPoint : charaData.getRainDpVec()) {
                            if (dataPoint == null || dataPoint.m_time == null) {
                                continue;
                            }
                            BigDecimal value = parseNaturalFlowValue(dataPoint.getFirstValue());
                            if (value != null) {
                                values.put(dataPoint.m_time.getTimeInMillis(), value);
                            }
                        }
                        if (!values.isEmpty()) {
                            stationSeries.put(
                                    naturalFlowSeriesKey(modelSchemeName, charaData.getNameRP()), values);
                        }
                    }
                }
            } catch (Exception e) {
                warnings.add(stationName + "面雨量读取失败：" + e.getClass().getSimpleName());
            }
            if (stationSeries.isEmpty()) {
                warnings.add(stationName + "没有可用于组合计算的大区间面雨量成果");
            }
            rainfallSeriesByStation.put(stationName, stationSeries);
        }
    }

    /**
     * 根据天然流量模式的新表头同步生成原页面兼容的三级表头，避免旧的“人工校正流量”表头残留。
     */
    private static List<List<Object>> buildDerivedFlowSpecialTableHeader(Object rawTableHeader) {
        List<Object> firstRow = new ArrayList<>();
        List<Object> secondRow = new ArrayList<>();
        List<Object> thirdRow = new ArrayList<>();
        String timeLabel = typeMap.get("时间");
        firstRow.add(timeLabel);
        secondRow.add(timeLabel);
        thirdRow.add(timeLabel);

        if (rawTableHeader instanceof List) {
            for (Object rawHeader : (List<?>) rawTableHeader) {
                JSONObject header = toJsonObject(rawHeader);
                if (header == null || TIME_STYLE.equals(header.getString("prop"))) {
                    continue;
                }
                Object rawChildren = header.get("children");
                if (!(rawChildren instanceof List) || ((List<?>) rawChildren).isEmpty()) {
                    continue;
                }

                JSONObject firstCell = new JSONObject();
                firstCell.put("colspan", ((List<?>) rawChildren).size());
                firstCell.put("label", header.getString("label"));
                firstRow.add(firstCell);

                for (Object rawChild : (List<?>) rawChildren) {
                    JSONObject child = toJsonObject(rawChild);
                    if (child == null) {
                        continue;
                    }
                    String modelScheme = child.getString("modelSchName");
                    if (StringUtils.isBlank(modelScheme)) {
                        modelScheme = child.getString("modelScheme");
                    }
                    if (StringUtils.isBlank(modelScheme)) {
                        modelScheme = child.getString("label");
                    }
                    secondRow.add(modelScheme);

                    String unit = child.getString("unit");
                    if (StringUtils.isBlank(unit)) {
                        unit = child.getString("label");
                    }
                    thirdRow.add(unit);
                }
            }
        }
        return Arrays.asList(firstRow, secondRow, thirdRow);
    }

    /**
     * 使用各预报对象已经计算完成的“大区间流量”成果，按雅砻江配置顺序逐时段累计天然流量。
     *
     * <p>即使调用方只查询六个业务电站，本方法也会在内部读取孟底沟和卡拉两个中间预报对象，
     * 从而保证杨房沟、锦西及其下游电站的累计口径完整。任一上游区间缺失的时刻不按 0 补值。</p>
     */
    private static Map<String, Object> buildYalongNaturalFlowResult(
            String userName,
            String basinName,
            List<String> requestedSectionNames,
            List<Integer> typeList,
            List<String> selectedModelSchemes,
            RSTime.RSTimeType rsTimeType,
            Map<String, Object> originalResult) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("flowType", NATURAL_FLOW_TYPE);
        result.put("unit", StringConstant.flowUnit);
        result.put("chartType", "line");

        List<String> warnings = new ArrayList<>();
        if (!"雅砻江流域".equals(basinName)) {
            warnings.add("天然流量逐级累计目前只适用于雅砻江流域");
            result.put("tableHeader", Collections.emptyList());
            result.put("tableData", Collections.emptyList());
            result.put("warnings", warnings);
            return result;
        }

        List<String> requestedStations = requestedSectionNames.stream()
                .map(FloodResults::normalizeYalongNaturalFlowStation)
                .filter(YalongNaturalFlowCalculator.STATION_ORDER::contains)
                .distinct()
                .sorted(Comparator.comparingInt(YalongNaturalFlowCalculator.STATION_ORDER::indexOf))
                .collect(Collectors.toList());
        for (String requestedName : requestedSectionNames) {
            String normalizedName = normalizeYalongNaturalFlowStation(requestedName);
            if (!YalongNaturalFlowCalculator.STATION_ORDER.contains(normalizedName)) {
                warnings.add("天然流量不支持电站：" + requestedName);
            }
        }

        Map<String, Map<String, Map<Long, BigDecimal>>> intervalSeriesByStation = new LinkedHashMap<>();
        Map<String, Map<String, Object>> seriesMetadata = new LinkedHashMap<>();
        readYalongWholeRegionFlowSeries(userName, basinName, typeList, selectedModelSchemes,
                intervalSeriesByStation, seriesMetadata, warnings);

        Map<String, Map<String, Map<Long, BigDecimal>>> naturalFlowByStation =
                YalongNaturalFlowCalculator.calculate(intervalSeriesByStation);
        if (requestedStations.contains("两河口")) {
            replaceLianghekouDerivedFlowWithInflow(
                    naturalFlowByStation, userName, basinName, typeList, selectedModelSchemes, warnings);
        }
        List<JSONObject> tableHeader = new ArrayList<>();
        JSONObject timeHeader = new JSONObject();
        timeHeader.put("prop", TIME_STYLE);
        timeHeader.put("label", typeMap.get("时间"));
        tableHeader.add(timeHeader);
        Map<String, JSONObject> tableRows = new LinkedHashMap<>();

        for (String stationName : requestedStations) {
            Map<String, Map<Long, BigDecimal>> stationNaturalSeries = naturalFlowByStation.get(stationName);
            if (stationNaturalSeries == null) {
                stationNaturalSeries = Collections.emptyMap();
            }
            Map<String, Object> singleStation = buildYalongDerivedFlowStationData(
                    stationName, stationName, NATURAL_FLOW_TYPE,
                    YalongNaturalFlowCalculator.intervalNamesThrough(stationName),
                    stationNaturalSeries, seriesMetadata, rsTimeType, tableRows);

            JSONObject stationHeader = new JSONObject();
            stationHeader.put("stationName", stationName);
            stationHeader.put("label", "两河口".equals(stationName)
                    ? "两河口-入库流量" : stationName + "-天然流量");
            stationHeader.put("children", singleStation.get("tableHeader"));
            tableHeader.add(stationHeader);

            if (((List<?>) singleStation.get("series")).isEmpty()) {
                warnings.add(stationName + "天然流量无有效公共时刻数据");
            }
        }

        // 天然流量图仍需配套展示供应商原成果中的面雨量。只复制面雨量字段，
        // 不把人工校正流量等其他原表字段混入 naturalFlow.tableData。
        mergeRainfallIntoDerivedFlowTable(
                originalResult, requestedStations, tableRows, tableHeader, NATURAL_FLOW_TYPE);

        List<JSONObject> tableData = tableRows.values().stream()
                .sorted(Comparator.comparing(row -> {
                    try {
                        return DataTransferUtil.stringToCalendar(
                                row.getString(TIME_STYLE), rsTimeType, RSTime.RSTimeFormat.LINE);
                    } catch (Exception e) {
                        return null;
                    }
                }, Comparator.nullsLast(Comparator.naturalOrder())))
                .collect(Collectors.toList());

        result.put("tableHeader", tableHeader);
        result.put("tableData", tableData);
        result.put("warnings", warnings);
        return result;
    }

    /**
     * 将供应商按配置对象输出的局部区间流量，合成为智能体使用的业务大区间流量。
     * 杨房沟对应“两河口-孟底沟 + 孟底沟-杨房沟”，锦西对应
     * “杨房沟-卡拉 + 卡拉-锦西”；其余业务电站直接使用自身局部区间成果。
     */
    private static Map<String, Object> buildYalongIntervalFlowResult(
            String userName,
            String basinName,
            List<String> requestedSectionNames,
            List<Integer> typeList,
            List<String> selectedModelSchemes,
            RSTime.RSTimeType rsTimeType,
            Map<String, Object> originalResult) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("flowType", INTERVAL_FLOW_TYPE);
        result.put("unit", StringConstant.flowUnit);
        result.put("chartType", "line");

        List<String> warnings = new ArrayList<>();
        if (!"雅砻江流域".equals(basinName)) {
            warnings.add("业务大区间流量合并目前只适用于雅砻江流域");
            result.put("tableHeader", Collections.emptyList());
            result.put("tableData", Collections.emptyList());
            result.put("warnings", warnings);
            return result;
        }

        List<String> requestedStations = requestedSectionNames.stream()
                .map(FloodResults::normalizeYalongNaturalFlowStation)
                .filter(YalongNaturalFlowCalculator.BUSINESS_STATION_ORDER::contains)
                .distinct()
                .sorted(Comparator.comparingInt(
                        YalongNaturalFlowCalculator.BUSINESS_STATION_ORDER::indexOf))
                .collect(Collectors.toList());
        for (String requestedName : requestedSectionNames) {
            String normalizedName = normalizeYalongNaturalFlowStation(requestedName);
            if (!YalongNaturalFlowCalculator.BUSINESS_STATION_ORDER.contains(normalizedName)) {
                warnings.add("区间流量不支持电站：" + requestedName);
            }
        }

        Map<String, Map<String, Map<Long, BigDecimal>>> localIntervals = new LinkedHashMap<>();
        Map<String, Map<String, Object>> seriesMetadata = new LinkedHashMap<>();
        readYalongWholeRegionFlowSeries(userName, basinName, typeList, selectedModelSchemes,
                localIntervals, seriesMetadata, warnings);
        Map<String, Map<String, Map<Long, BigDecimal>>> businessIntervals =
                YalongNaturalFlowCalculator.calculateBusinessIntervals(localIntervals);
        if (requestedStations.contains("两河口")) {
            replaceLianghekouDerivedFlowWithInflow(
                    businessIntervals, userName, basinName, typeList, selectedModelSchemes, warnings);
        }

        List<JSONObject> tableHeader = new ArrayList<>();
        JSONObject timeHeader = new JSONObject();
        timeHeader.put("prop", TIME_STYLE);
        timeHeader.put("label", typeMap.get("时间"));
        tableHeader.add(timeHeader);
        Map<String, JSONObject> tableRows = new LinkedHashMap<>();
        Map<String, String> intervalNameByStation = requestedStations.stream()
                .collect(Collectors.toMap(
                        stationName -> stationName,
                        YalongNaturalFlowCalculator::businessIntervalName,
                        (first, second) -> first,
                        LinkedHashMap::new));

        for (String stationName : requestedStations) {
            Map<String, Map<Long, BigDecimal>> stationIntervalSeries =
                    businessIntervals.getOrDefault(stationName, Collections.emptyMap());
            String intervalName = YalongNaturalFlowCalculator.businessIntervalName(stationName);
            List<String> components =
                    YalongNaturalFlowCalculator.businessIntervalComponents(stationName);
            Map<String, Object> singleStation = buildYalongDerivedFlowStationData(
                    stationName, intervalName, INTERVAL_FLOW_TYPE, components,
                    stationIntervalSeries, seriesMetadata, rsTimeType, tableRows);

            JSONObject stationHeader = new JSONObject();
            stationHeader.put("stationName", stationName);
            stationHeader.put("label", "两河口".equals(stationName)
                    ? "两河口-入库流量" : intervalName + "-区间流量");
            stationHeader.put("children", singleStation.get("tableHeader"));
            tableHeader.add(stationHeader);

            if (((List<?>) singleStation.get("series")).isEmpty()) {
                warnings.add(intervalName + "区间流量无有效公共时刻数据");
            }
        }

        mergeRainfallIntoDerivedFlowTable(
                originalResult, requestedStations, tableRows, tableHeader, INTERVAL_FLOW_TYPE);
        renameYalongIntervalResultStations(tableHeader, tableRows, intervalNameByStation);

        List<JSONObject> tableData = tableRows.values().stream()
                .sorted(Comparator.comparing(row -> {
                    try {
                        return DataTransferUtil.stringToCalendar(
                                row.getString(TIME_STYLE), rsTimeType, RSTime.RSTimeFormat.LINE);
                    } catch (Exception e) {
                        return null;
                    }
                }, Comparator.nullsLast(Comparator.naturalOrder())))
                .collect(Collectors.toList());

        result.put("tableHeader", tableHeader);
        result.put("tableData", tableData);
        result.put("warnings", warnings);
        return result;
    }

    /**
     * 区间流量模式对外使用业务区间名，不暴露作为计算落点的下游电站名。
     * 同步修改表头元数据和 tableData 动态字段，确保前端可直接按表头 prop 取值。
     */
    private static void renameYalongIntervalResultStations(
            List<JSONObject> tableHeaders,
            Map<String, JSONObject> tableRows,
            Map<String, String> intervalNameByStation) {
        for (JSONObject header : tableHeaders) {
            renameYalongIntervalHeader(header, intervalNameByStation);
        }
        for (JSONObject row : tableRows.values()) {
            Map<String, Object> renamedValues = new LinkedHashMap<>();
            List<String> originalKeys = new ArrayList<>(row.keySet());
            for (String originalKey : originalKeys) {
                if (TIME_STYLE.equals(originalKey)) {
                    continue;
                }
                String renamedKey = replaceStationPrefix(originalKey, intervalNameByStation);
                if (!originalKey.equals(renamedKey)) {
                    renamedValues.put(renamedKey, row.remove(originalKey));
                }
            }
            row.putAll(renamedValues);
        }
    }

    private static void renameYalongIntervalHeader(
            JSONObject header,
            Map<String, String> intervalNameByStation) {
        String prop = header.getString("prop");
        if (StringUtils.isNotBlank(prop) && !TIME_STYLE.equals(prop)) {
            header.put("prop", replaceStationPrefix(prop, intervalNameByStation));
        }

        String stationName = header.getString("stationName");
        if (intervalNameByStation.containsKey(stationName)) {
            header.put("stationName", intervalNameByStation.get(stationName));
        }

        String label = header.getString("label");
        if (StringUtils.isNotBlank(label) && label.endsWith("-面雨量")) {
            header.put("label", replaceStationPrefix(label, intervalNameByStation));
        }

        Object rawChildren = header.get("children");
        if (rawChildren instanceof List) {
            for (Object rawChild : (List<?>) rawChildren) {
                JSONObject child = toJsonObject(rawChild);
                if (child != null) {
                    renameYalongIntervalHeader(child, intervalNameByStation);
                }
            }
        }
    }

    private static String replaceStationPrefix(
            String value,
            Map<String, String> intervalNameByStation) {
        for (Map.Entry<String, String> entry : intervalNameByStation.entrySet()) {
            String stationPrefix = entry.getKey() + "-";
            if (value.startsWith(stationPrefix)) {
                return entry.getValue() + value.substring(entry.getKey().length());
            }
        }
        return value;
    }

    /**
     * 将多站成果表中的面雨量原值按 Time 合并进派生流量表，并补齐对应表头。
     * 这里直接复用原结果，确保雨量时间、精度、模型方案和字段名与页面单站成果一致。
     */
    private static void mergeRainfallIntoDerivedFlowTable(
            Map<String, Object> originalResult,
            List<String> requestedStations,
            Map<String, JSONObject> derivedFlowRows,
            List<JSONObject> derivedFlowHeaders,
            String flowType) {
        if (originalResult == null || CollUtil.isEmpty(requestedStations)
                || derivedFlowRows == null || derivedFlowRows.isEmpty()) {
            return;
        }

        Object rawHeaders = originalResult.get("tableHeader");
        Object rawRows = originalResult.get("tableData");
        if (!(rawHeaders instanceof List) || !(rawRows instanceof List)) {
            return;
        }

        Map<String, List<JSONObject>> rainHeadersByStation = new LinkedHashMap<>();
        Set<String> rainProps = new LinkedHashSet<>();
        List<JSONObject> leafHeaders = new ArrayList<>();
        for (Object rawHeader : (List<?>) rawHeaders) {
            collectResultLeafHeaders(rawHeader, leafHeaders);
        }
        for (JSONObject child : leafHeaders) {
            if (!"rain".equals(child.getString("type"))) {
                continue;
            }
            String prop = child.getString("prop");
            String stationName = normalizeYalongNaturalFlowStation(child.getString("stationName"));
            if (!requestedStations.contains(stationName)) {
                stationName = stationNameByResultProp(prop, requestedStations);
            }
            if (stationName == null) {
                continue;
            }
            rainHeadersByStation.computeIfAbsent(stationName, key -> new ArrayList<>())
                    .add(JSONObject.parseObject(child.toJSONString()));
            rainProps.add(prop);
        }
        if (rainProps.isEmpty()) {
            return;
        }

        for (Object rawRow : (List<?>) rawRows) {
            JSONObject sourceRow = toJsonObject(rawRow);
            if (sourceRow == null) {
                continue;
            }
            String time = sourceRow.getString(TIME_STYLE);
            JSONObject targetRow = derivedFlowRows.get(time);
            if (targetRow == null) {
                continue;
            }
            for (String prop : rainProps) {
                if (sourceRow.containsKey(prop)) {
                    targetRow.put(prop, sourceRow.get(prop));
                }
            }
        }

        // 表头按“时间 -> 站点面雨量 -> 站点天然流量”的顺序排列，便于前端逐站绘图。
        Map<String, JSONObject> flowHeaderByStation = new LinkedHashMap<>();
        JSONObject timeHeader = null;
        for (JSONObject header : derivedFlowHeaders) {
            if (TIME_STYLE.equals(header.getString("prop"))) {
                timeHeader = header;
                continue;
            }
            String stationName = header.getString("stationName");
            if (StringUtils.isNotBlank(stationName)) {
                flowHeaderByStation.put(stationName, header);
                continue;
            }
            String label = header.getString("label");
            String suffix = "-" + flowType;
            if (label != null && label.endsWith(suffix)) {
                flowHeaderByStation.put(label.substring(0, label.length() - suffix.length()), header);
            }
        }

        derivedFlowHeaders.clear();
        if (timeHeader != null) {
            derivedFlowHeaders.add(timeHeader);
        }
        for (String stationName : requestedStations) {
            List<JSONObject> stationRainHeaders = rainHeadersByStation.get(stationName);
            if (CollUtil.isNotEmpty(stationRainHeaders)) {
                JSONObject rainGroup = new JSONObject();
                rainGroup.put("label", stationName + "-面雨量");
                rainGroup.put("children", stationRainHeaders);
                derivedFlowHeaders.add(rainGroup);
            }
            JSONObject flowHeader = flowHeaderByStation.get(stationName);
            if (flowHeader != null) {
                derivedFlowHeaders.add(flowHeader);
            }
        }
    }

    private static JSONObject toJsonObject(Object value) {
        if (value instanceof JSONObject) {
            return (JSONObject) value;
        }
        if (value instanceof Map) {
            return new JSONObject((Map<String, Object>) value);
        }
        return null;
    }

    private static String stationNameByResultProp(String prop, List<String> stationNames) {
        if (StringUtils.isBlank(prop)) {
            return null;
        }
        for (String stationName : stationNames) {
            if (prop.startsWith(stationName + "-")) {
                return stationName;
            }
        }
        int separatorIndex = prop.indexOf('-');
        if (separatorIndex > 0) {
            String normalizedPrefix = normalizeYalongNaturalFlowStation(
                    prop.substring(0, separatorIndex));
            if (stationNames.contains(normalizedPrefix)) {
                return normalizedPrefix;
            }
        }
        return null;
    }

    /**
     * 直接读取供应商计算会话中的大区间流量成果。
     *
     * <p>{@link HFWebService#getSecForecastListMap} 是页面展示接口，会根据窗口配置中的
     * “大区间流量”开关裁剪字段。派生流量属于后台业务计算，不能因为页面关闭该曲线就失去
     * 计算原料，因此这里读取 {@link HFForeResCharaData#getWholeRegDpVec()} 原始成果。</p>
     */
    private static void readYalongWholeRegionFlowSeries(
            String userName,
            String basinName,
            List<Integer> typeList,
            List<String> selectedModelSchemes,
            Map<String, Map<String, Map<Long, BigDecimal>>> intervalSeriesByStation,
            Map<String, Map<String, Object>> seriesMetadata,
            List<String> warnings) {
        HydroForecastObj forecastObj = hfWebService.forecastMap.get(userName);
        if (forecastObj == null) {
            warnings.add("当前用户没有已初始化的预报计算会话");
            for (String stationName : YalongNaturalFlowCalculator.STATION_ORDER) {
                intervalSeriesByStation.put(stationName, Collections.emptyMap());
            }
            return;
        }

        Map<String, String> foreObjMap = resolveSectionForeObjMap(
                basinName, YalongNaturalFlowCalculator.STATION_ORDER);
        Calendar forecastBeginTime = null;
        HFRunConSet runConSet = hfWebService.getRunconset(userName);
        if (runConSet != null) {
            forecastBeginTime = runConSet.getForeBTime();
        }
        if (forecastBeginTime == null) {
            warnings.add("未找到当前会话的预报起始时间，无法按起报时间计算流量成果");
        }
        // 派生流量由预报大区间流量合并或逐级累加，只允许使用起报时刻及其后的成果。
        // 不能使用 showBTime；它包含“前延展示时段”，会把起报前的历史区间流量混入结果。
        final long forecastBeginMillis = forecastBeginTime == null
                ? Long.MAX_VALUE : forecastBeginTime.getTimeInMillis();

        for (String stationName : YalongNaturalFlowCalculator.STATION_ORDER) {
            String currentForeObjName = foreObjMap.getOrDefault(stationName, stationName);
            Map<String, Map<Long, BigDecimal>> stationSeries = new LinkedHashMap<>();
            try {
                List<String> modelSchemeNames = hfWebService.getAllModelNameByForeObj(
                        userName, currentForeObjName);
                if (modelSchemeNames == null) {
                    modelSchemeNames = Collections.emptyList();
                }
                for (String modelSchemeName : modelSchemeNames) {
                    if (CollUtil.isNotEmpty(selectedModelSchemes)
                            && !selectedModelSchemes.contains(modelSchemeName)) {
                        continue;
                    }
                    for (Integer sequenceType : typeList) {
                        if (sequenceType == null) {
                            continue;
                        }
                        HFForeResCharaData charaData = forecastObj.getSingleTypeCharaData(
                                basinName, currentForeObjName, modelSchemeName, stationName, sequenceType);
                        if (charaData == null || CollUtil.isEmpty(charaData.getWholeRegDpVec())) {
                            continue;
                        }

                        String dataSetName = charaData.getNameWholeREGQ();
                        if (StringUtils.isBlank(dataSetName)) {
                            dataSetName = wholeRegionFlowDataSetName(sequenceType);
                        }
                        if (!WHOLE_REGION_FLOW_DATA_SETS.contains(dataSetName)) {
                            continue;
                        }

                        Map<Long, BigDecimal> values = new LinkedHashMap<>();
                        for (HFDataPoint dataPoint : charaData.getWholeRegDpVec()) {
                            if (dataPoint == null || dataPoint.m_time == null
                                    || dataPoint.m_time.getTimeInMillis() < forecastBeginMillis) {
                                continue;
                            }
                            BigDecimal value = parseNaturalFlowValue(dataPoint.getFirstValue());
                            if (value != null) {
                                values.put(dataPoint.m_time.getTimeInMillis(), value);
                            }
                        }
                        if (values.isEmpty()) {
                            continue;
                        }

                        String seriesKey = naturalFlowSeriesKey(modelSchemeName, dataSetName);
                        stationSeries.put(seriesKey, values);
                        if (!seriesMetadata.containsKey(seriesKey)) {
                            Map<String, Object> metadata = new LinkedHashMap<>();
                            metadata.put("modelScheme", modelSchemeName);
                            metadata.put("dataSetName", dataSetName);
                            metadata.put("unit", StringConstant.flowUnit);
                            metadata.put("type", "flow");
                            seriesMetadata.put(seriesKey, metadata);
                        }
                    }
                }
            } catch (Exception e) {
                warnings.add(stationName + "大区间流量读取失败：" + e.getClass().getSimpleName());
            }
            if (stationSeries.isEmpty()) {
                warnings.add(stationName + "没有可用于派生流量计算的大区间流量成果");
            }
            intervalSeriesByStation.put(stationName, stationSeries);
        }
    }

    private static String wholeRegionFlowDataSetName(int sequenceType) {
        switch (sequenceType) {
            case 1:
                return "m_WholeRegFPAvgQCal";
            case 2:
                return "m_WholeRegFPMaxQCal";
            case 3:
                return "m_WholeRegFPMinQCal";
            default:
                return "m_WholeRegQCal";
        }
    }

    private static Map<String, Object> buildYalongDerivedFlowStationData(
            String stationName,
            String displayName,
            String flowType,
            List<String> components,
            Map<String, Map<Long, BigDecimal>> stationFlowSeries,
            Map<String, Map<String, Object>> seriesMetadata,
            RSTime.RSTimeType rsTimeType,
            Map<String, JSONObject> tableRows) {
        Map<String, Object> stationData = new LinkedHashMap<>();
        stationData.put("chartTitle", displayName + flowType + "图");
        stationData.put("unit", StringConstant.flowUnit);
        stationData.put("chartType", "line");
        stationData.put("components", components);
        stationData.put("formula", String.join(" + ", components));

        Map<String, Map<String, Map<Long, BigDecimal>>> seriesByModel = new LinkedHashMap<>();
        for (Map.Entry<String, Map<Long, BigDecimal>> entry : stationFlowSeries.entrySet()) {
            String modelSchemeName = naturalFlowModelScheme(entry.getKey());
            String dataSetName = naturalFlowDataSetName(entry.getKey());
            seriesByModel.computeIfAbsent(modelSchemeName, key -> new LinkedHashMap<>())
                    .put(dataSetName, entry.getValue());
        }

        List<Map<String, Object>> seriesList = new ArrayList<>();
        List<JSONObject> stationTableHeader = new ArrayList<>();
        for (Map.Entry<String, Map<String, Map<Long, BigDecimal>>> modelEntry : seriesByModel.entrySet()) {
            String modelSchemeName = modelEntry.getKey();
            Map<String, Map<Long, BigDecimal>> modelSeries = modelEntry.getValue();
            Map<Long, BigDecimal> observedSeries = modelSeries.get("m_WholeRegQCal");
            List<String> futureDataSets = modelSeries.keySet().stream()
                    .filter(name -> !"m_WholeRegQCal".equals(name))
                    .collect(Collectors.toList());
            if (futureDataSets.isEmpty() && observedSeries != null) {
                futureDataSets = Collections.singletonList("m_WholeRegQCal");
            }

            for (String dataSetName : futureDataSets) {
                Map<Long, BigDecimal> mergedValues = new TreeMap<>();
                if (observedSeries != null) {
                    mergedValues.putAll(observedSeries);
                }
                if (!"m_WholeRegQCal".equals(dataSetName)) {
                    mergedValues.putAll(modelSeries.get(dataSetName));
                }
                if (mergedValues.isEmpty()) {
                    continue;
                }

                String scenario = naturalFlowScenario(dataSetName);
                String prop = stationName + "-" + flowType + "-" + modelSchemeName + "-" + scenario;
                List<JSONObject> chartData = new ArrayList<>();
                for (Map.Entry<Long, BigDecimal> valueEntry : mergedValues.entrySet()) {
                    Calendar time = Calendar.getInstance();
                    time.setTimeInMillis(valueEntry.getKey());
                    String timeText = DataTransferUtil.CalendarToString(
                            time, rsTimeType, RSTime.RSTimeFormat.LINE);
                    BigDecimal value = naturalFlowScale(valueEntry.getValue());

                    JSONObject point = new JSONObject();
                    point.put("time", timeText);
                    point.put("value", value);
                    chartData.add(point);

                    JSONObject row = tableRows.computeIfAbsent(timeText, key -> {
                        JSONObject newRow = new JSONObject();
                        newRow.put(TIME_STYLE, key);
                        return newRow;
                    });
                    row.put(prop, value);
                }

                Map<String, Object> series = new LinkedHashMap<>();
                series.put("name", displayName + flowType + "-" + scenario);
                series.put("prop", prop);
                series.put("modelScheme", modelSchemeName);
                series.put("scenario", scenario);
                series.put("dataSetName", dataSetName);
                series.put("unit", naturalFlowUnit(
                        seriesMetadata.get(naturalFlowSeriesKey(modelSchemeName, dataSetName))));
                series.put("chartData", chartData);
                seriesList.add(series);

                JSONObject header = new JSONObject();
                header.put("prop", prop);
                header.put("label", modelSchemeName + "-" + scenario);
                header.put("unit", series.get("unit"));
                header.put("type", "flow");
                header.put("modelScheme", modelSchemeName);
                header.put("scenario", scenario);
                stationTableHeader.add(header);
            }
        }

        stationData.put("series", seriesList);
        stationData.put("tableHeader", stationTableHeader);
        if (seriesList.size() == 1) {
            stationData.put("chartData", seriesList.get(0).get("chartData"));
        }
        return stationData;
    }

    private static String normalizeYalongNaturalFlowStation(String stationName) {
        if (stationName == null) {
            return null;
        }
        String name = stationName.trim();
        switch (name) {
            case "木绒":
                return "两河口";
            case "长海":
                return "杨房沟";
            case "锦屏一级":
                return "锦西";
            case "桐子林":
                return "若水";
            default:
                return name;
        }
    }

    private static BigDecimal parseNaturalFlowValue(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty() || "-".equals(text) || "--".equals(text)
                || "null".equalsIgnoreCase(text) || "nan".equalsIgnoreCase(text)) {
            return null;
        }
        try {
            BigDecimal decimal = new BigDecimal(text);
            return decimal.compareTo(BigDecimal.valueOf(-99D)) == 0 ? null : decimal;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static BigDecimal naturalFlowScale(BigDecimal value) {
        return value.setScale(3, RoundingMode.HALF_UP);
    }

    private static String naturalFlowSeriesKey(String modelSchemeName, String dataSetName) {
        return modelSchemeName + NATURAL_FLOW_SERIES_SEPARATOR + dataSetName;
    }

    private static String naturalFlowModelScheme(String seriesKey) {
        int splitIndex = seriesKey.indexOf(NATURAL_FLOW_SERIES_SEPARATOR);
        return splitIndex < 0 ? seriesKey : seriesKey.substring(0, splitIndex);
    }

    private static String naturalFlowDataSetName(String seriesKey) {
        int splitIndex = seriesKey.indexOf(NATURAL_FLOW_SERIES_SEPARATOR);
        return splitIndex < 0 ? "" : seriesKey.substring(splitIndex + NATURAL_FLOW_SERIES_SEPARATOR.length());
    }

    private static String naturalFlowScenario(String dataSetName) {
        switch (dataSetName) {
            case "m_WholeRegFPAvgQCal":
                return "倾向值";
            case "m_WholeRegFPMaxQCal":
                return "上限值";
            case "m_WholeRegFPMinQCal":
                return "下限值";
            default:
                return "实际值";
        }
    }

    private static Object naturalFlowUnit(Map<String, Object> metadata) {
        if (metadata == null || metadata.get("unit") == null
                || StringUtils.isBlank(String.valueOf(metadata.get("unit")))) {
            return StringConstant.flowUnit;
        }
        return metadata.get("unit");
    }

    /**
     * 将前端虚拟分组中的断面名称解析为供应商接口要求的真实预报对象名称。
     *
     * <p>优先兼容“每站一个 foreObj”的新方案；若站名不是 foreObj，则遍历该流域
     * 各预报对象的全部断面（包含 outSection、interSection 和 firstSection）进行反查，
     * 从而兼容“一个总出口 + 多个中间断面”的旧方案。</p>
     */
    private static Map<String, String> resolveSectionForeObjMap(String basinName, List<String> sectionNames) {
        Map<String, String> result = new LinkedHashMap<>();
        if (StringUtils.isBlank(basinName) || CollUtil.isEmpty(sectionNames)) {
            return result;
        }

        for (String schemeName : hfWebService.getAllSchemeNameList()) {
            List<String> basinNames = hfWebService.getAllBasinNameList(schemeName);
            if (CollUtil.isEmpty(basinNames) || !basinNames.contains(basinName)) {
                continue;
            }

            List<String> foreObjNames = hfWebService.getAllForeObjNameList(schemeName, basinName);
            if (CollUtil.isEmpty(foreObjNames)) {
                continue;
            }

            // 新方案：站名本身就是独立预报对象名，保持原有优先级。
            for (String sectionName : sectionNames) {
                if (!result.containsKey(sectionName) && foreObjNames.contains(sectionName)) {
                    result.put(sectionName, sectionName);
                }
            }

            // 旧方案：站点位于某个总预报对象的中间断面拓扑中。
            for (String candidateForeObjName : foreObjNames) {
                List<HFSection> allSections = HFWebService.getAllSectionByForeObj(
                        schemeName, basinName, candidateForeObjName);
                if (CollUtil.isEmpty(allSections)) {
                    continue;
                }
                Set<String> allSectionNames = allSections.stream()
                        .filter(Objects::nonNull)
                        .map(HFSection::getName)
                        .filter(Objects::nonNull)
                        .collect(Collectors.toSet());
                for (String sectionName : sectionNames) {
                    if (!result.containsKey(sectionName) && allSectionNames.contains(sectionName)) {
                        result.put(sectionName, candidateForeObjName);
                    }
                }
            }
        }
        return result;
    }

    private static Double getAvgFlowByTime(String time, Map<String, Double> map, String timeType) {
        DateField dateField = DateField.HOUR_OF_DAY;
        String datePattern = "MM-DD HH";
        switch (timeType) {
            case "日":
                dateField = DateField.DAY_OF_YEAR;
                datePattern = "MM-DD";
        }
        DateTime dateTime = DateUtil.offset(DateUtil.parseDateTime(time), dateField, 1);
        String timePattern = DateUtil.format(dateTime, datePattern);

        return map.get(timePattern);
    }

    public static Message updateRunoffParam(JSONObject params) {

        String userName = params.getString("userName");
        String schemeName = params.getString("schemeName");
        Map<String, Map<String, String>> answer = new HashMap<>();
        JSONObject dataObj = params.getJSONObject("data");
        for (String key : dataObj.keySet()) {
            JSONObject innerObj = dataObj.getJSONObject(key);
            Map<String, String> innerMap = new HashMap<>();
            for (String innerKey : innerObj.keySet()) {
                innerMap.put(innerKey, innerObj.getString(innerKey));
            }
            answer.put(key, innerMap);
        }

        boolean flag = hfWebService.modifyUnitParam(userName, schemeName, answer);

        if (!flag) {
            return new Message().ok(HttpStatus.HTTP_OK, "error");
        }

        return new Message().ok(HttpStatus.HTTP_OK, "success");
    }

    public static Message getNWPProductInfo(JSONObject params) {

        String userName = params.getString("userName");
        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", hfWebService.getNWPProductInfo(userName));
    }

    private static Map<String, Double> getAllAvgFlowByTime(Map<String, JSONObject> o, String senid, String timeType, int year) {

        Map<String, Double> map = new HashMap<>();
        if (MapUtil.isNotEmpty(o)) {
            Optional<Long> maxTime = o.keySet().stream().map(x -> DateUtil.parseDateTime(x).getTime()).max(Long::compareTo);
            Optional<Long> minTime = o.keySet().stream().map(x -> DateUtil.parseDateTime(x).getTime()).min(Long::compareTo);

            Calendar startCalendar = TimeFunc.add(TimeFunc.add(DateUtil.calendar(minTime.get()), timeType.equals("日") ? 5 : 6, 1), 0, -year);
            Calendar endCalendar = TimeFunc.add(TimeFunc.add(DateUtil.calendar(maxTime.get()), timeType.equals("日") ? 5 : 6, 1), 0, -1);

            String table = "hourdb";
            String datePattern = "MM-DD HH";
            String DateUtilPattern = "MM-dd HH";
            switch (timeType) {
                case "日":
                    table = "daydb";
                    datePattern = "MM-DD";
                    DateUtilPattern = "MM-dd";
            }
            String startDate = DateUtil.format(DateUtil.date(startCalendar), DateUtilPattern);
            String endDate = DateUtil.format(DateUtil.date(endCalendar), DateUtilPattern);

            String sql = "select TO_CHAR(time, '" + datePattern + "') as time,avg(v) as v from  " + table +
                    " where senid = " + senid + "  and time>='" + DateUtil.formatDateTime(DateUtil.date(startCalendar)) + "' and time<='" + DateUtil.formatDateTime(DateUtil.date(endCalendar)) + "'" +
                    " and  TO_CHAR(time, '" + datePattern + "') >='" + startDate + "' and  TO_CHAR(time, '" + datePattern + "') <='" + endDate + "' group by TO_CHAR(time, '" + datePattern + "')";

            try {
                ResultSetInterface rs = DBOpUtil.exeHisDBSelSqlWeb(sql);
                if (rs != null) {
                    for (int i = 0; i < rs.getRowNum(); i++) {
                        String time = rs.getString(i, 0);
                        Double v = rs.getDouble(i, 1);
                        map.put(time, v);
                    }
                }
            } catch (Exception e) {
                e.printStackTrace();
            }


        }
        return map;
    }

    //获取指定时间多年均值
    private static Double getAvgFlow(String senid, String type, Calendar time, int years) {
        Double flow = null;
        time = TimeFunc.add(time, type.equals("日") ? 5 : 6, 1);
        String table = "hourdb";
        switch (type) {
            case "日":
                table = "daydb";
        }
        String sql = "select avg(v) from " + table + " where senid = " + senid;
        if (years > 0) {
            sql += " and (1 = 0";
            for (int i = 1; i <= years; i++) {
                sql += " or time = " + TimeFunc.toDbString(TimeFunc.add(time, 0, -i));
            }
            sql += ")";
        } else {
            //达梦
            sql += " and to_char(time,'MM-DD hh24:mi:ss') = '" + TimeFunc.getFormatStr(time, "MM-dd HH:mm:ss") + "'";
        }
        try {
            ResultSetInterface rs = DBOpUtil.exeHisDBSelSqlWeb(sql);
            if (rs.getRowNum() > 0) flow = rs.getDouble(0, 0);
        } catch (Exception e) {
        }
        return flow;
    }

    public static Message updateForecast(JSONObject params) {

        //45.更新预报界面序列展示控制策略
        //对应方法：boolean updateShowConfigByMap(String userName, Map<String, Boolean> showConfigMap)
        //传入参数：用户名，序列展示控制接口返回格式
        //返回格式：true代表更新成功，false代表失败

        String userName = params.getString("userName");

        Map<String, Boolean> showConfigMap = JSONObject.parseObject(params.getJSONObject("showConfigMap").toJSONString(), Map.class);

        boolean flag = hfWebService.updateShowConfigByMap(userName, showConfigMap);

        if (flag) {
            return new Message().ok(666, "success");
        }

        return new Message().error(333, "error");
    }

    public static Message simulation(JSONObject params) {

        //31.模拟仿真计算
        //对应方法：void simuForecast(String userName, String basinName, String foreObjName, String sectionName)
        //传入参数：用户名，流域名，预报对象名，修改了预报过程的断面名

        String userName = params.getString("userName");

        String ly = params.getString("ly");

        String ybdx = params.getString("ybdx");

        String dm = params.getString("dm");

        //方案类型
        String falx = params.getString("falx");

        //模型方案名称
        List<String> modelSchName = JSONArray.parseArray(params.getJSONArray("modelSchName").toJSONString(), String.class);

        //预报对象名
        List<String> foreObjNameVec = JSONObject.parseArray(params.getString("ybdxs"), String.class);

        //对应方法：void simuForecast(String userName, String foreObjName, String modelSchName,String sectionName)
        //传入参数：用户名，预报对象名，模型方案名，修改了预报过程的断面名
        modelSchName.forEach(x -> {
            hfWebService.simuForecast(userName, ybdx, x, dm);
        });


        return jisuan(foreObjNameVec, ly, falx, userName);


    }


    public static Message achievementUpdate(JSONObject params) {
        System.out.println("params" + params);

        String userName = params.getString("userName");
        RSTime.RSTimeType rsTimeType = getTimeKey(userName);
        //流域名basinName
        String basinName = params.getString("ly");

        String dx = params.getString("dx");

        List<JSONObject> list = JSONObject.parseArray(JSON.toJSONString(params.getJSONArray("data")), JSONObject.class);

        list.forEach(x -> {

            Set<String> set = x.keySet();
            Calendar time = null;
            try {
                time = DataTransferUtil.stringToCalendar(x.getString(TIME_STYLE), rsTimeType, RSTime.RSTimeFormat.LINE);
            } catch (Exception e) {
                e.printStackTrace();
            }

            Calendar finalTime = time;
            set.forEach(k -> {
                if (!k.equals(TIME_STYLE) && k.indexOf("-") != -1) {
                    List<String> t = Arrays.asList(k.split("-"));
                    //预报对象名
                    String foreObjName = t.get(0);
                    //模型方案名
                    String modelSchName = t.get(2);
                    //断面名
                    String sectionName = dx;
                    //预报序列名
                    String dpVecName = t.get(t.size() - 1);

                    Map<Calendar, Double> dataMap = new HashMap<>();
                    Double value = x.getDouble(k);

                    dataMap.put(finalTime, value);
                    //对应方法：void modifyForecastData(String userName,  String foreObjName, String 		modelSchName,String sectionName, String dpVecName, Map<Calendar, Double> dataMap)
                    //传入参数：用户名，预报对象名，模型方案名，断面名，预报序列名，数据map   m_FPAvgRCQCal
                    hfWebService.modifyForecastData(params.getString("userName"), sectionName, modelSchName, foreObjName, dpVecName, dataMap);

                }
            });

        });

        return floodCalculation(params, false);
    }


    public static Message dataSave(JSONObject params) {

        Map<String, Vector<String>> foreObjSchemeMap = new LinkedHashMap<String, Vector<String>>();
        //预报对象
        List<String> list = JSONObject.parseArray(JSON.toJSONString(params.getJSONArray("data")), String.class);
        list.forEach(x -> {
            //根据预报对象获取方案名
            List<String> l = hfWebService.getAllModelNameByForeObj(params.getString("userName"), x);
            Vector<String> schemeVec = new Vector<String>();
            l.forEach(k -> {
                schemeVec.add(k);
            });
            foreObjSchemeMap.put(x, schemeVec);
        });

        hfWebService.saveHFRes(params.getString("userName"), params.getString("name"), foreObjSchemeMap);
        //saveAbnormalWeather(params);
        return new Message().ok(666, "保存成功");
    }


    public static Message selectResult(JSONObject params) {
        String schemeTimeType = StringUtils.trimToEmpty(params.getString("schemeTimeType"));
        if (!schemeTimeType.isEmpty() && !"全部".equals(schemeTimeType)
                && !"小时".equals(schemeTimeType) && !"日".equals(schemeTimeType)) {
            return new Message().error(400, "schemeTimeType 仅支持小时、日或全部");
        }

        //是根据预报制作时间还是预报依据时间筛选（true为制作时间）
        boolean isYBTOrYBDT = params.getBoolean("isYBTOrYBDT");

        //开始时间
        Calendar bTime = null;

        Calendar eTime = null;

        if (StringUtils.isNotBlank(params.getString("bTime"))) {
            bTime = TimeUtil.strToCalendarByFormat(params.getString("bTime"), 99);
        }
        if (StringUtils.isNotBlank(params.getString("eTime"))) {
            eTime = TimeUtil.strToCalendarByFormat(params.getString("eTime"), 99);
        }

        List<String> ybrList = JSONObject.parseArray(JSON.toJSONString(params.getJSONArray("ybrList")), String.class);

        List<Map<String, Object>> list = HFWebService.getFilteredResultMap(isYBTOrYBDT, bTime, eTime, ybrList, defaulttype);

        return new Message().ok(666, "success").addData("data", filterResultSchemeTimeType(list, schemeTimeType));
    }

    static List<Map<String, Object>> filterResultSchemeTimeType(List<Map<String, Object>> rows, String type) {
        if (StringUtils.isBlank(type) || "全部".equals(type)) return rows;
        if (rows == null) return Collections.emptyList();
        return rows.stream().filter(row -> row != null && type.equals(row.get("时间类型")))
                .collect(Collectors.toList());
    }


    public static Message selectInformation(JSONObject params) {

        Map<String, Object> result = new HashMap<>();

        Map mapTypes = JSON.parseObject(params.toJSONString());

        /*
         * 兼容外部程序只传预报员、不传预报制作时间/依据时间的详情查询。
         * 供应商 getSingleResultMapList 会直接解析这两个时间，空字符串会抛 ParseException；
         * 因此仅在时间缺失时，从 HFIDX 中查找该预报员最新的一组结果并补齐业务主键。
         * 正常携带时间的前端请求不进入此分支，继续保持原有精确查询行为。
         */
        if (isSavedResultTimeMissing(mapTypes)) {
            Map<String, Object> latestResultKey = getLatestSavedResultKey(mapTypes);
            if (latestResultKey == null) {
                return new Message().error(HttpStatus.HTTP_NOT_FOUND,
                        "未找到该预报员可用的最新预报结果，请传入预报制作时间和预报依据时间");
            }
            mapTypes.putAll(latestResultKey);
        }

        System.out.println("正在获取HFWebService.getSingleResultMapList数据1"+ "-----------" + Instant.now());
        List<Map<String, String>> list = HFWebService.getSingleResultMapList(mapTypes, defaulttype);
        System.out.println("已完成HFWebService.getSingleResultMapList获取数据");

        result.put("top", list);


        Map<String, List<JSONObject>> map = null;
        //默认获取第一条，获取详细信息
        if (null != list && list.size() > 0) {
            Map<String, String> m = list.get(0);

            JSONObject json = (JSONObject) JSONObject.toJSON(m);

            map = getResultDataByTime(json);

        }

        result.put("buttom", map);


        return new Message().ok(666, "success").addData("data", result);


    }

    /**
     * 判断供应商详情查询所需的两个时间字段是否缺失。
     */
    private static boolean isSavedResultTimeMissing(Map<String, Object> resultMap) {
        return isBlankMapValue(resultMap, StringConstant.ForecastMakeTimeString)
                || isBlankMapValue(resultMap, StringConstant.ForecastBaseTimeString);
    }

    private static boolean isBlankMapValue(Map<String, Object> resultMap, String key) {
        Object value = resultMap.get(key);
        return value == null || StringUtils.isBlank(String.valueOf(value));
    }

    /**
     * 查询当前预报员最新一组短期预报结果的制作时间和依据时间。
     *
     * <p>只取一行用于确定 YBT + YBDT + YBR 业务主键，后续详情仍统一交给供应商接口读取。
     * FORECASTTYPE 对历史数据可能为空，因此按 0 兼容处理。</p>
     */
    private static Map<String, Object> getLatestSavedResultKey(Map<String, Object> requestMap) {
        Object makerValue = requestMap.get(StringConstant.ForecastMakerString);
        String forecastMaker = makerValue == null ? null : String.valueOf(makerValue).trim();
        if (StringUtils.isBlank(forecastMaker)) {
            return null;
        }

        String fields = HFIdx.strFields;
        String sql = "SELECT " + fields
                + " FROM (SELECT " + fields
                + " FROM HFIDX WHERE YBR = ? AND NVL(FORECASTTYPE, 0) = 0"
                + " ORDER BY YBT DESC, YBDT DESC) WHERE ROWNUM = 1";
        List<HFIdx> latestRows = DBManager.executeSql(sql, HFIdx.class,
                new Object[]{forecastMaker}, "WDS");
        if (latestRows == null || latestRows.isEmpty()) {
            return null;
        }

        HFIdx latest = latestRows.get(0);
        if (latest.getYbt() == null || latest.getYbdt() == null) {
            return null;
        }

        Map<String, Object> latestResultKey = new HashMap<>();
        latestResultKey.put(StringConstant.ForecastMakeTimeString,
                RSTime.transTimeToStr(latest.getYbt(), RSTime.RSTimeFormat.LINE, true));
        latestResultKey.put(StringConstant.ForecastBaseTimeString,
                RSTime.transTimeToStr(latest.getYbdt(), RSTime.RSTimeFormat.LINE, true));
        latestResultKey.put(StringConstant.ForecastMakerString, latest.getYbr());
        return latestResultKey;
    }


    public static Map<String, List<JSONObject>> getResultDataByTime(JSONObject params) {


        Map<String, List<JSONObject>> result = new HashMap<>();

        //对应方法：static List<ADXLD> getSingleResultList(Long adid, Calendar ybt)
        //传入参数：预报点号，预报制作时间
        //返回格式：ADXLD对象的序列，其中getDT获取时间，getD获取预报值，getFp获取预报值对应的预报降雨

        Map mapTypes = JSON.parseObject(params.toJSONString());

        String fldIdStr = null;

        //峡江专用
        if (defaulttype == 2) {
            fldIdStr = (String) mapTypes.get("方案描述");
        }

        System.out.println("正在获取HFWebService.getSingleResultList数据2" + "-----------" + Instant.now());
        Object[] arr = HFWebService.getSingleResultList(mapTypes, fldIdStr, defaulttype);
        System.out.println("已完成HFWebService.getSingleResultList获取数据");

        Map<Calendar, Map<String, String>> map = (Map) arr[0];

        Map<String, String> map1 = (Map) arr[1];

        List<JSONObject> v = new LinkedList<>();

        //表头
        List<JSONObject> tableHeader = new LinkedList<>();

        JSONObject jsonObject = new JSONObject();
        jsonObject.put("prop", TIME_STYLE);
        jsonObject.put("label", typeMap.get("时间"));
        tableHeader.add(jsonObject);

//        for (Calendar calendar : map.keySet()) {
//            Map<String, String> trMap = map.get(calendar);
//
//            for (String str : trMap.keySet()) {
//                JSONObject tr = new JSONObject();
//                tr.put("prop", str);
//                tr.put("label", str);
//                tr.put("type", map1.get(str));
//                tableHeader.add(tr);
//            }
//            break;
//        }

        for (String str : map1.keySet()) {
            JSONObject tr = new JSONObject();
            tr.put("prop", str);
            tr.put("label", str);
            tr.put("type", map1.get(str));
            tableHeader.add(tr);
        }

        //组装数据
        for (Calendar calendar : map.keySet()) {
            Map<String, String> trMap = map.get(calendar);

            String time = TimeUtil.CalendarToStringByFormat(calendar, "yyyy-MM-dd HH:mm:ss");

            JSONObject js = (JSONObject) JSONObject.toJSON(trMap);

            js.put(TIME_STYLE, time);

            v.add(js);
        }

        result.put("tableHeader", tableHeader);
        result.put("tableData", v);


//        list.forEach(x -> {
//
//            JSONObject j = JSONObject.parseObject(JSON.toJSONString(x));
//            j.put("dt", TimeUtil.CalendarToStringByFormat(x.getDt(), "yyyy-MM-dd HH:mm:ss"));
//            v.add(j);
//        });

        return result;

    }

    public static Map<String, Map<String, List<List<String>>>> getAllResultByOne(JSONObject params) {

        Map<String, Map<String, List<List<String>>>> result = new LinkedHashMap<>();

        Map mapTypes = JSON.parseObject(params.toJSONString());

        List<Map<String, String>> list = HFWebService.getSingleResultMapList(mapTypes, defaulttype);

        for (Map<String, String> x : list) {
            String fldIdStr = null;
            //峡江专用
            if (defaulttype == 2) {
                fldIdStr = (String) mapTypes.get("方案描述");
            }

            // 水位不单独建表，合并到对应流量成果表的最后一列。
            if (SavedWaterLevelExport.isWaterLevel(x.get("预报结果类型"))) {
                continue;
            }

            Object[] arr = HFWebService.getSingleResultList(x, fldIdStr, defaulttype);

            Map<Calendar, Map<String, String>> map = (Map) arr[0];

            Map<String, String> map1 = (Map) arr[1];

            List<List<String>> tableHeader = new LinkedList<>();
            List<List<String>> tableData = new LinkedList<>();
            tableHeader.add(Collections.singletonList("时间"));

            for (String str : map1.keySet()) {
                List<String> v = new ArrayList<>();
                v.add(str);
                tableHeader.add(v);
            }


            //组装数据
            for (Calendar calendar : map.keySet()) {

                List<String> v = new ArrayList<>();
                Map<String, String> trMap = map.get(calendar);
                String time = TimeUtil.CalendarToStringByFormat(calendar, "yyyy-MM-dd HH:mm:ss");
                v.add(time);

                for (int i = 1; i < tableHeader.size(); i++) {
                    v.add(trMap.get(tableHeader.get(i).get(0)));
                }

                tableData.add(v);
            }


            Map<String, List<List<String>>> value = new HashMap<>();
            value.put("tableHeader", tableHeader);
            value.put("tableData", tableData);

            Map<String, String> waterIndex = SavedWaterLevelExport.findMatchingWater(x, list);
            SavedWaterLevelExport.appendColumn(value, waterIndex == null ? null
                    : SavedWaterLevelExport.read(waterIndex, fldIdStr, defaulttype));

            result.put(x.get("预报断面") + " - " + x.get("预报结果类型"), value);

        }


        return result;


    }

    public static Message getHisRegionRainMap(JSONObject params) {

        String fanAn = params.getString("fanAn");

        Integer timeStep = params.getInteger("timeStep");

        timeStep = null == timeStep ? 1 : timeStep;

        Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Double>>> map = hfWebService.getHisRegionRainMap(params.getString("userName"), fanAn, timeStep);
        if (wholeRegionMapRainfallEnabled) map = WholeRegionMapRainfall.history(map);


        List<JSONObject> tableData = new LinkedList<>();

        Set<JSONObject> tableHeader = new LinkedHashSet<>();

        JSONObject object = new JSONObject();

        object.put("prop", "Time");

        object.put("label", "时间");

        tableHeader.add(object);

        for (Calendar key : map.keySet()) {
            //将Calendar转string
            String time = TimeUtil.CalendarToStringByFormat(key, "yyyy-MM-dd HH:mm:ss");

            Map<HFForeObj, Map<HFSchRegion, Double>> value = map.get(key);

            JSONObject js = new JSONObject();

            js.put("Time", time);


            for (HFForeObj hFForeObj : value.keySet()) {

                //添加表头数据
                JSONObject tr = new JSONObject();

                tr.put("label", hFForeObj.getName());

                Map<HFSchRegion, Double> v = value.get(hFForeObj);


                Set<JSONObject> set = new LinkedHashSet<>();

                for (HFSchRegion hfSchRegion : v.keySet()) {

                    JSONObject td = new JSONObject();
                    td.put("label", hfSchRegion.getName());
                    td.put("prop", hfSchRegion.getId() + "");
                    td.put("topLabel", hFForeObj.getName());
                    td.put("showName", hfSchRegion.getName());
                    set.add(td);
                    //
                    DecimalFormat decimalFormat = new DecimalFormat("#.0");

                    Double d = v.get(hfSchRegion);

                    js.put(hfSchRegion.getId() + "", null != d ? Double.parseDouble(decimalFormat.format(d)) : d);
                }

                tr.put("children", set);

                tableHeader.add(tr);
            }
            tableData.add(js);


        }


        return new Message().ok(666, "success").addData("tableHeader", tableHeader).addData("tableData", tableData);
    }

    public static Message getRainfallByLy(JSONObject params) {

        //Map<Calendar, Map<HFForeObj, Map<HFSchUnit, Double>>> getHisRainDataMap(String userName, String basinName)
        //传入参数：用户名，流域名
        //返回格式：外层map的主键是时间，从实际计算时间开始到预报依据时间结束，内层map的主键是单元对象，值是面雨量值，单元对象有getid方法跟getName方法

        String fanAn = params.getString("fanAn");

        Integer timeStep = params.getInteger("timeStep");

        timeStep = null == timeStep ? 1 : timeStep;

        Map<Calendar, Map<HFForeObj, Map<HFSchUnit, Double>>> map = hfWebService.getHisRainDataMap(params.getString("userName"), fanAn, timeStep);


        List<JSONObject> tableData = new LinkedList<>();

        Set<JSONObject> tableHeader = new LinkedHashSet<>();

        JSONObject object = new JSONObject();

        object.put("prop", "Time");

        object.put("label", "时间");

        tableHeader.add(object);

        for (Calendar key : map.keySet()) {
            //将Calendar转string
            String time = TimeUtil.CalendarToStringByFormat(key, "yyyy-MM-dd HH:mm:ss");

            Map<HFForeObj, Map<HFSchUnit, Double>> value = map.get(key);

            JSONObject js = new JSONObject();

            js.put("Time", time);


            for (HFForeObj hFForeObj : value.keySet()) {

                //添加表头数据
                JSONObject tr = new JSONObject();

                tr.put("label", hFForeObj.getName());


                Map<HFSchUnit, Double> v = value.get(hFForeObj);


                Set<JSONObject> set = new LinkedHashSet<>();

                for (HFSchUnit hfSchUnit : v.keySet()) {

                    JSONObject td = new JSONObject();
                    td.put("label", hfSchUnit.getName());
                    td.put("prop", hfSchUnit.getId() + "");
                    td.put("topLabel", hFForeObj.getName());
                    td.put("showName", hfSchUnit.getName());
                    set.add(td);
                    //
                    DecimalFormat decimalFormat = new DecimalFormat("#.0");

                    Double d = v.get(hfSchUnit);

                    js.put(hfSchUnit.getId() + "", null != d ? Double.parseDouble(decimalFormat.format(d)) : d);
                }

                tr.put("children", set);

                tableHeader.add(tr);
            }
            tableData.add(js);


        }

        return new Message().ok(666, "success").addData("tableHeader", tableHeader).addData("tableData", tableData);
    }

    public static Message getHisPreRainDataMap(JSONObject params) {

        //对应方法：Map<Calendar, Map<HFForeObj, Map<HFPreStation, String>>> getHisPreRainDataMap(String userName, String modelName, int timeStep)
        //传入参数：用户名、方案名、显示步长
        //返回格式：雨量站数据

        String fanAn = params.getString("fanAn");

        Integer timeStep = params.getInteger("timeStep");

        timeStep = null == timeStep ? 1 : timeStep;

        //Map<Calendar, Map<HFPreStation, String>>
        Map<Calendar, Map<HFPreStation, String>> map = hfWebService.getHisPreRainDataMap(params.getString("userName"), fanAn, timeStep);
        Map<Long, Map<String, Double>> extra = Collections.emptyMap();
        String mapId = params.getString("thiessenMapId");
        if (mapRainStations != null && mapId != null && !map.isEmpty()) {
            try {
                HFRunConSet run = hfWebService.getRunconset(params.getString("userName"));
                String step = run.getTimeType() == RSTime.RSTimeType.RSDay ? "day" : "hour";
                Set<String> ids = new LinkedHashSet<>(mapRainStations.supplementaryIds(mapId, step));
                for (Map<HFPreStation, String> row : map.values()) {
                    for (HFPreStation station : row.keySet()) ids.remove(String.valueOf(station.getPreStaSenid()));
                }
                if (!ids.isEmpty()) extra = MapStationRainfall.read(ids, run, timeStep);
            } catch (RuntimeException ex) {
                org.slf4j.LoggerFactory.getLogger(FloodResults.class).warn("地图站雨量读取失败，保留原实况数据", ex);
            }
        }

        List<JSONObject> tableData = new LinkedList<>();

        Set<JSONObject> tableHeader = new LinkedHashSet<>();

        JSONObject object = new JSONObject();

        object.put("prop", "Time");

        object.put("label", "时间");

        tableHeader.add(object);


        for (Calendar key : map.keySet()) {
            //将Calendar转string
            String time = TimeUtil.CalendarToStringByFormat(key, "yyyy-MM-dd HH:mm:ss");

            Map<HFPreStation, String> value = map.get(key);

            JSONObject js = new JSONObject();

            js.put("Time", time);

            js.putAll(extra.getOrDefault(key.getTimeInMillis(), Collections.emptyMap()));
            for (HFPreStation hfPreStation : value.keySet()) {

                String name = hfPreStation.getName();

                //值
                String v = value.get(hfPreStation);

                JSONObject td = new JSONObject();
                td.put("label", name);
                td.put("prop", hfPreStation.getPreStaSenid() + "");

                td.put("showName", name);

                tableHeader.add(td);

                js.put(hfPreStation.getPreStaSenid() + "", v);

            }

            tableData.add(js);

//            for (HFForeObj hFForeObj : value.keySet()) {
//
//                //添加表头数据
//                JSONObject tr = new JSONObject();
//
//                tr.put("label", hFForeObj.getName());
//
//
//                Map<HFPreStation, String> v = value.get(hFForeObj);
//
//
//                Set<JSONObject> set = new LinkedHashSet<>();
//
//                for (HFPreStation hfPreStation : v.keySet()) {
//
//                    JSONObject td = new JSONObject();
//                    td.put("label", hfPreStation.getName());
//                    td.put("prop", hfPreStation.getPreStaSenid() + "");
//                    td.put("topLabel", hFForeObj.getName());
//                    td.put("showName", hfPreStation.getName());
//                    set.add(td);
//
//                    String d = v.get(hfPreStation);
//
//                    js.put(hfPreStation.getPreStaSenid() + "", d);
//                }
//
//                tr.put("children", set);
//
//                tableHeader.add(tr);
//            }
//            tableData.add(js);


        }


//        List<Map<String, Object>> mapValue = hfWebService.getBasinRainDataList(params.getString("userName"), fanAn, timeStep,false,true);

        return new Message().ok(666, "success").addData("tableHeader", tableHeader).addData("tableData", tableData);

    }

    public static Message firstInit(JSONObject params) throws Exception {
        String userName = params.getString("userName");
        hfWebService.initialize(userName, hWindow, hfScheme);

        // initialize 会创建当前用户的 HydroForecastObj；开关、源列表和权重都必须在初始化后查询。
        boolean multiSourceWeightedRainEnabled = hfWebService.isMultiSourceWeightedRainEnabled(userName);
        //根据用户获取预报降雨源
        List<String> list = hfWebService.getAllFutureRainSource(userName);

        //24.获取选中的预报降雨源
        //对应方法：String getSelectedRainSourceName(String userName)
        //传入参数：用户名
        //返回格式：选中的预报降雨源名称

        String rainSourceName = hfWebService.getSelectedRainSourceName(userName);
        //获取左侧树
        JSONArray tree = getTree();
        return new Message().ok(HttpStatus.HTTP_OK, "success")
                .addData("isMultiSourceWeightedRainEnabled", multiSourceWeightedRainEnabled)
                .addData("rainSource", list)
                .addData("rainSourceName", rainSourceName)
                .addData("tree", tree);
    }

    /**
     * 查询当前用户对应项目是否启用了多产品预报降雨加权。
     *
     * <p>当前供应商组件以 userName 对应的 HydroForecastObj 保存会话状态，因此页面应先调用
     * {@code flood_first_init} 完成用户初始化。页面首次初始化可直接使用 firstInit 响应中的同名字段，
     * 本接口用于后续按需重新查询，不会主动 initialize，避免清空用户上次成功权重。</p>
     */
    public static Message isMultiSourceWeightedRainEnabled(JSONObject params) {
        String userName = params.getString("userName");
        if (StringUtils.isBlank(userName)) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "userName不能为空");
        }

        boolean enabled = hfWebService.isMultiSourceWeightedRainEnabled(userName);
        return new Message().ok(HttpStatus.HTTP_OK, "success")
                .addData("isMultiSourceWeightedRainEnabled", enabled);
    }

    /**
     * 查询当前用户可选的全部预报降雨源。
     *
     * <p>列表完全以供应商接口返回值为准：功能开启时由供应商追加且只追加一个“多产品加权”，
     * 功能关闭或旧配置缺少开关时不返回该虚拟源。本方法不自行追加、不去数据库查询虚拟源。</p>
     */
    public static Message getAllFutureRainSource(JSONObject params) {
        String userName = params.getString("userName");
        if (StringUtils.isBlank(userName)) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "userName不能为空");
        }

        List<String> rainSource = hfWebService.getAllFutureRainSource(userName);
        if (rainSource == null) {
            rainSource = Collections.emptyList();
        }
        String rainSourceName = hfWebService.getSelectedRainSourceName(userName);
        return new Message().ok(HttpStatus.HTTP_OK, "success")
                .addData("rainSource", rainSource)
                .addData("rainSourceName", rainSourceName);
    }

    /**
     * 获取当前用户应该在权重弹窗中展示的权重。
     *
     * <p>首次使用由供应商返回全部真实源的默认等权；计算成功后返回该用户上次成功权重。
     * 本接口只读取供应商返回的副本，不在 Spring Boot 层缓存或持久化。</p>
     */
    public static Message getCurrentWeightedRainWeights(JSONObject params) {
        String userName = params.getString("userName");
        if (StringUtils.isBlank(userName)) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "userName不能为空");
        }
        if (!hfWebService.isMultiSourceWeightedRainEnabled(userName)) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "当前项目未启用多产品预报降雨加权");
        }

        Map<String, Double> weights = hfWebService.getCurrentWeightedRainWeights(userName);
        if (weights == null) {
            weights = Collections.emptyMap();
        }
        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("weights", weights);
    }

    /**
     * 按前端提交的新权重重新计算多产品预报降雨。
     *
     * <p>校验规则与供应商约定保持一致：权重允许为 0，不允许负数、NaN 或 Infinity，
     * 至少一个真实产品权重大于 0；不要求权重和为 1，也不会在本层自动归一化。
     * 只有供应商计算成功后才返回最新生效权重，计算失败不会覆盖上一次成功权重。</p>
     */
    public static Message readWeightedRainDataBySubtype(JSONObject params) {
        String userName = params.getString("userName");
        String basinName = params.getString("ly");
        if (StringUtils.isBlank(userName)) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "userName不能为空");
        }
        if (StringUtils.isBlank(basinName)) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "ly（流域名称）不能为空");
        }
        if (!hfWebService.isMultiSourceWeightedRainEnabled(userName)) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "当前项目未启用多产品预报降雨加权");
        }

        JSONObject weightObject = params.getJSONObject("weights");
        if (weightObject == null || weightObject.isEmpty()) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "weights不能为空");
        }

        // 真实产品名称以供应商当前源列表为准，明确排除运行时虚拟源“多产品加权”。
        List<String> allRainSources = hfWebService.getAllFutureRainSource(userName);
        Set<String> realRainSources = allRainSources == null
                ? Collections.emptySet()
                : allRainSources.stream()
                .filter(StringUtils::isNotBlank)
                .filter(source -> !MULTI_SOURCE_WEIGHTED_RAIN_NAME.equals(source))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (realRainSources.isEmpty()) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "当前项目没有可用于加权的真实预报降雨源");
        }

        Map<String, Double> weights = new LinkedHashMap<>();
        boolean hasPositiveWeight = false;
        for (Map.Entry<String, Object> entry : weightObject.entrySet()) {
            String sourceName = entry.getKey();
            if (MULTI_SOURCE_WEIGHTED_RAIN_NAME.equals(sourceName)) {
                return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "weights不能包含虚拟源“多产品加权”");
            }
            if (!realRainSources.contains(sourceName)) {
                return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "未知的预报降雨源：" + sourceName);
            }

            Double weight = parseFiniteWeight(entry.getValue());
            if (weight == null) {
                return new Message().error(HttpStatus.HTTP_BAD_REQUEST,
                        "预报降雨源“" + sourceName + "”的权重必须是有限数字");
            }
            if (weight < 0D) {
                return new Message().error(HttpStatus.HTTP_BAD_REQUEST,
                        "预报降雨源“" + sourceName + "”的权重不能为负数");
            }

            // 保留值为 0 的真实产品，并将用户原始数值直接传给供应商，不做归一化。
            weights.put(sourceName, weight);
            if (weight > 0D) {
                hasPositiveWeight = true;
            }
        }

        if (!hasPositiveWeight) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "至少一个真实预报降雨源的权重必须大于0");
        }

        final boolean calculated;
        try {
            calculated = hfWebService.readWeightedRainDataBySubtype(userName, basinName, weights);
        } catch (Exception e) {
            // 不在异常分支重新计算或回退默认权重，确保供应商保存的上一次成功权重不被覆盖。
            return new Message().error(HttpStatus.HTTP_INTERNAL_ERROR,
                    "多产品预报降雨加权计算异常：" + e.getMessage());
        }
        if (!calculated) {
            return new Message().error(HttpStatus.HTTP_INTERNAL_ERROR,
                    "多产品预报降雨加权计算失败，已保留上一次成功权重");
        }

        Map<String, Double> currentWeights = hfWebService.getCurrentWeightedRainWeights(userName);
        return new Message().ok(HttpStatus.HTTP_OK, "多产品预报降雨加权计算成功")
                .addData("rainSourceName", MULTI_SOURCE_WEIGHTED_RAIN_NAME)
                .addData("weights", currentWeights == null ? Collections.emptyMap() : currentWeights);
    }

    /**
     * 将 JSON 中的数字或数字文本转换为供应商所需的 Double，并拒绝 NaN、正负 Infinity 和非数字值。
     */
    private static Double parseFiniteWeight(Object value) {
        if (value == null || (!(value instanceof Number) && !(value instanceof CharSequence))) {
            return null;
        }
        try {
            double weight = Double.parseDouble(String.valueOf(value).trim());
            return Double.isNaN(weight) || Double.isInfinite(weight) ? null : weight;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static JSONArray getTree() throws Exception {

        JSONArray array = null;

        File file = new File(System.getProperty("user.dir") + "/conf/forecast/Tree.xml");
        if (file.exists()) {
            Document winDocument = XmlUtil.readXML(file);
            String winXmlStr = XmlUtil.toStr(winDocument);
            JSONObject js = JSONObject.parseObject(JSONUtil.parseFromXml(winXmlStr).toString());
            JSONObject root = js.getJSONObject("root");
            if (root != null && root.get("basinTree") instanceof JSONArray) {
                array = js.getJSONObject("root").getJSONArray("basinTree");
            } else {
                array = new JSONArray();
                array.add(root.getJSONObject("basinTree"));
            }

            array = getTree(array);

        }

        return array;
    }

    private static JSONArray getTree(JSONArray array) {

        for (int i = 0; i < array.size(); i++) {

            JSONObject js = array.getJSONObject(i);

            Object children = js.get("children");
            if (children != null && children instanceof JSONObject) {
                JSONObject jsonObject = js.getJSONObject("children");
                JSONArray jsonArray = new JSONArray();
                jsonArray.add(jsonObject);
                js.put("children", jsonArray);
            } else if (children != null && children instanceof JSONArray) {
                JSONArray jsonArray = js.getJSONArray("children");
                getTree(jsonArray); // 递归处理子节点，但不返回
            }

        }

        return array;
    }

    public static Message getRainfallBySource(JSONObject params) {


        String fanAn = params.getString("fanAn");

        String userName = params.getString("userName");

        String ly = params.getString("ly");
        String rainSourceName = params.getString("rainSourceName");

        //25.重新读取降雨预报数据
        //对应方法：boolean readRainDataBySource(String userName, String basinName, String rainSourceName)
        //传入参数：用户名，流域名，选中的降雨预报源名称
        //返回格式：如果读取成功则返回true



        boolean isRead = hfWebService.readRainDataBySource(userName, ly, rainSourceName);

        if (!isRead) {
            if (MULTI_SOURCE_WEIGHTED_RAIN_NAME.equals(rainSourceName)) {
                boolean enabled = hfWebService.isMultiSourceWeightedRainEnabled(userName);
                String message = enabled
                        ? "多产品预报降雨加权计算失败，已保留上一次成功权重"
                        : "当前项目未启用多产品预报降雨加权";
                return new Message().error(enabled ? HttpStatus.HTTP_INTERNAL_ERROR : HttpStatus.HTTP_BAD_REQUEST,
                        message);
            }
            return new Message().error(HttpStatus.HTTP_INTERNAL_ERROR, "切换降雨源失败");
        }

        RSTime.RSTimeType rsTimeType = getTimeKey(userName);

        Integer timeStep = params.getInteger("timeStep");


        //是否展示上下线
        boolean isMax = null == params.getBoolean("isMax") ? false : params.getBoolean("isMax");

        //单元id
        Long unitId = params.getLong("unitId");

        timeStep = null == timeStep ? 1 : timeStep;

        //Map<Calendar, Map<HFForeObj, Map<HFSchUnit, Map<String, Double>>>> getForeRainDataMap(String userName, String basinName)
        //传入参数：用户名，流域名
        Map<Calendar, Map<HFForeObj, Map<HFSchUnit, Map<String, Double>>>> map = hfWebService.getForeRainDataMap(userName, fanAn, timeStep, isMax);

        List<JSONObject> tableData = new LinkedList<>();

        Set<JSONObject> tableHeader = new LinkedHashSet<>();

        JSONObject object = new JSONObject();

        object.put("prop", TIME_STYLE);

        object.put("label", "时间");

        tableHeader.add(object);

        for (Calendar calendar : map.keySet()) {
            //将Calendar转string
            String time = DataTransferUtil.CalendarToString(calendar, rsTimeType, RSTime.RSTimeFormat.LINE);

            JSONObject js = new JSONObject();

            js.put(TIME_STYLE, time);

            Map<HFForeObj, Map<HFSchUnit, Map<String, Double>>> mapOne = map.get(calendar);

            for (HFForeObj hFForeObj : mapOne.keySet()) {

                //添加表头数据
                JSONObject tr = new JSONObject();

                tr.put("label", hFForeObj.getName());

                Map<HFSchUnit, Map<String, Double>> v = mapOne.get(hFForeObj);

                Set<JSONObject> set = new LinkedHashSet<>();

                for (HFSchUnit hfSchUnit : v.keySet()) {

                    if (null != unitId && !StrUtil.equalsAnyIgnoreCase(hfSchUnit.getId(), unitId.toString())) {
                        continue;
                    }
                    Map<String, Double> va = v.get(hfSchUnit);

                    String preStaForeID = hfSchUnit.getUnitPrepRegion().getPreStaForeID(); //倾向值
                    String preStaMaxForeID = hfSchUnit.getUnitPrepRegion().getPreStaMaxForeID();//上限值
                    String preStaMinForeID = hfSchUnit.getUnitPrepRegion().getPreStaMinForeID();//下限

                    JSONObject p = new JSONObject();
                    p.put("label", hfSchUnit.getName());

                    p.put("topLabel", hFForeObj.getName());
                    JSONArray array = new JSONArray();


                    //1:倾向值,2:上限值,3:下限值
                    if (null != va.get("下限值")) {
                        JSONObject td3 = new JSONObject();
                        td3.put("label", "下限值");
                        td3.put("showName", hfSchUnit.getName());
                        td3.put("prop", preStaMinForeID + "");
                        td3.put("dataType", 3);
                        td3.put("ybdx", hFForeObj.getName());
                        td3.put("unitId", hfSchUnit.getId());
                        array.add(td3);

                        js.put(preStaMinForeID + "", va.get("下限值"));
                    }


                    if (null != va.get("倾向值")) {
                        JSONObject td1 = new JSONObject();
                        td1.put("showName", hfSchUnit.getName());
                        td1.put("label", "倾向值");
                        td1.put("prop", preStaForeID + "");
                        td1.put("dataType", 1);
                        td1.put("ybdx", hFForeObj.getName());
                        td1.put("unitId", hfSchUnit.getId());
                        array.add(td1);
                        js.put(preStaForeID + "", va.get("倾向值"));

                    }

                    if (null != va.get("上限值")) {
                        JSONObject td2 = new JSONObject();
                        td2.put("showName", hfSchUnit.getName());
                        td2.put("label", "上限值");
                        td2.put("dataType", 2);
                        td2.put("prop", preStaMaxForeID + "");
                        td2.put("ybdx", hFForeObj.getName());
                        td2.put("unitId", hfSchUnit.getId());
                        array.add(td2);

                        js.put(preStaMaxForeID + "", va.get("上限值"));

                    }

                    p.put("children", array);
                    set.add(p);


                }

                tr.put("children", set);

                tableHeader.add(tr);
            }
            tableData.add(js);


        }


        return new Message().ok(666, "success").addData("tableHeader", tableHeader).addData("tableData", tableData);
    }

    public static Message getRainfallDataBySource(JSONObject params) {


        String fanAn = params.getString("fanAn");

        String userName = params.getString("userName");

        String ly = params.getString("ly");
        String rainSourceName = params.getString("rainSourceName");

        //25.重新读取降雨预报数据
        //对应方法：boolean readRainDataBySource(String userName, String basinName, String rainSourceName)
        //传入参数：用户名，流域名，选中的降雨预报源名称
        //返回格式：如果读取成功则返回true



        /*boolean isRead = hfWebService.readRainDataBySource(userName, ly, rainSourceName);

        if (!isRead) {
            return new Message().error(HttpStatus.HTTP_INTERNAL_ERROR, "切换降雨源失败");
        }*/

        RSTime.RSTimeType rsTimeType = getTimeKey(userName);

        Integer timeStep = params.getInteger("timeStep");


        //是否展示上下线
        boolean isMax = null == params.getBoolean("isMax") ? false : params.getBoolean("isMax");

        //单元id
        Long unitId = params.getLong("unitId");

        timeStep = null == timeStep ? 1 : timeStep;

        //Map<Calendar, Map<HFForeObj, Map<HFSchUnit, Map<String, Double>>>> getForeRainDataMap(String userName, String basinName)
        //传入参数：用户名，流域名
        Map<Calendar, Map<HFForeObj, Map<HFSchUnit, Map<String, Double>>>> map = hfWebService.getForeRainDataMap(userName, fanAn, timeStep, isMax);

        List<JSONObject> tableData = new LinkedList<>();

        Set<JSONObject> tableHeader = new LinkedHashSet<>();

        JSONObject object = new JSONObject();

        object.put("prop", TIME_STYLE);

        object.put("label", "时间");

        tableHeader.add(object);

        for (Calendar calendar : map.keySet()) {
            //将Calendar转string
            String time = DataTransferUtil.CalendarToString(calendar, rsTimeType, RSTime.RSTimeFormat.LINE);

            JSONObject js = new JSONObject();

            js.put(TIME_STYLE, time);

            Map<HFForeObj, Map<HFSchUnit, Map<String, Double>>> mapOne = map.get(calendar);

            for (HFForeObj hFForeObj : mapOne.keySet()) {

                //添加表头数据
                JSONObject tr = new JSONObject();

                tr.put("label", hFForeObj.getName());

                Map<HFSchUnit, Map<String, Double>> v = mapOne.get(hFForeObj);

                Set<JSONObject> set = new LinkedHashSet<>();

                for (HFSchUnit hfSchUnit : v.keySet()) {

                    if (null != unitId && !StrUtil.equalsAnyIgnoreCase(hfSchUnit.getId(), unitId.toString())) {
                        continue;
                    }
                    Map<String, Double> va = v.get(hfSchUnit);

                    String preStaForeID = hfSchUnit.getUnitPrepRegion().getPreStaForeID(); //倾向值
                    String preStaMaxForeID = hfSchUnit.getUnitPrepRegion().getPreStaMaxForeID();//上限值
                    String preStaMinForeID = hfSchUnit.getUnitPrepRegion().getPreStaMinForeID();//下限

                    JSONObject p = new JSONObject();
                    p.put("label", hfSchUnit.getName());

                    p.put("topLabel", hFForeObj.getName());
                    JSONArray array = new JSONArray();


                    //1:倾向值,2:上限值,3:下限值
                    if (null != va.get("下限值")) {
                        JSONObject td3 = new JSONObject();
                        td3.put("label", "下限值");
                        td3.put("showName", hfSchUnit.getName());
                        td3.put("prop", preStaMinForeID + "");
                        td3.put("dataType", 3);
                        td3.put("ybdx", hFForeObj.getName());
                        td3.put("unitId", hfSchUnit.getId());
                        array.add(td3);

                        js.put(preStaMinForeID + "", va.get("下限值"));
                    }


                    if (null != va.get("倾向值")) {
                        JSONObject td1 = new JSONObject();
                        td1.put("showName", hfSchUnit.getName());
                        td1.put("label", "倾向值");
                        td1.put("prop", preStaForeID + "");
                        td1.put("dataType", 1);
                        td1.put("ybdx", hFForeObj.getName());
                        td1.put("unitId", hfSchUnit.getId());
                        array.add(td1);
                        js.put(preStaForeID + "", va.get("倾向值"));

                    }

                    if (null != va.get("上限值")) {
                        JSONObject td2 = new JSONObject();
                        td2.put("showName", hfSchUnit.getName());
                        td2.put("label", "上限值");
                        td2.put("dataType", 2);
                        td2.put("prop", preStaMaxForeID + "");
                        td2.put("ybdx", hFForeObj.getName());
                        td2.put("unitId", hfSchUnit.getId());
                        array.add(td2);

                        js.put(preStaMaxForeID + "", va.get("上限值"));

                    }

                    p.put("children", array);
                    set.add(p);


                }

                tr.put("children", set);

                tableHeader.add(tr);
            }
            tableData.add(js);


        }


        return new Message().ok(666, "success").addData("tableHeader", tableHeader).addData("tableData", tableData);
    }

    public static long gettimeStemp(String time, String format) {

        SimpleDateFormat simpleDateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        if (!"".equals(format)) {
            simpleDateFormat = new SimpleDateFormat(format);
        }

        long timeStemp = 0;
        try {

            Date date = simpleDateFormat.parse(time);

            timeStemp = date.getTime();

        } catch (ParseException e) {
            e.printStackTrace();
        }
        return timeStemp;
    }

    public static Message getForecastSettings(JSONObject params) {
        //key的顺序
        List<String> order = new ArrayList<>();
        /*
            计算设置-获取当前时段设置
            对应方法：Map<String, HFWindowSpnParam> getTimePeriodValueMap(String userName, String schemeTypeStr)
            传入参数：用户名，方案类型
            返回格式：主键是时段设置类型，如预见期、校正时段，值是时段设置对象，有getValue方法可以获取当前选择的值，还有getMax以及getMin方法可以获取上限值跟下限值
         */
        Map<String, Object> formData = new HashMap<>();
        //用户名称
        String userName = params.getString("userName");
        //方案类型
        String falx = params.getString("falx");
        Map<String, HFWindowSpnParam> timeSetting = hfWebService.getTimePeriodValueMap(userName, falx);
        if (MapUtil.isNotEmpty(timeSetting)) {
            formData.put("timeSetting", timeSetting);
            order.add("timeSetting");
        }
        //48.计算设置-获取单一预报方案下所有水库断面的水库调度配置
        //对应方法：Map<String, Map<String, Object>> getDispatchSettingMap(String userName, String schemeTypeStr)
        //传入参数：用户名，方案类型名
        //返回格式：外层map的主键是断面名称，内层map的主键是调度配置属性名，值是配置属性值
        Map<String, Map<String, String>> dd = hfWebService.getDispatchSettingMap(userName, falx); //4
        if (MapUtil.isNotEmpty(dd)) {
            formData.put("dd", dd);
            order.add("dd");
        }
        /*
            获取模型方案设置
            Map<String, Map<String, Boolean>> getAllModelSelMap(String userName, String schemeTypeStr)
            传入参数：用户名，方案类型
            返回格式：外层主键是预报对象名，内层map的主键是模型方案名称，值是是否选中
         */

        Map<String, Map<String, Boolean>> value = hfWebService.getAllModelSelMap(userName, falx);
        if (MapUtil.isNotEmpty(value)) {
            //如果每个场站的方案只有一个则不显示
            boolean flag = false;
            for (String str : value.keySet()) {
                Map<String, Boolean> valueMap = value.get(str);
                if (valueMap.size() != 1) flag = true;
            }
            if (flag) {
                formData.put("mx", value);//2
                order.add("mx");
            }
        }
        /*
            获取模型边界流量交互方法设置
            Map<String, Map<String, Object>> getBoundarySettingMethods(String userName,String schemeTypeStr)
            传入参数：用户名，方案类型
            返回格式：外层map主键是断面名称，内层map的主键是属性，值是属性对应的值，包含方法列表以及选中方法号
         */

        Map<String, Map<String, Object>> map = hfWebService.getBoundarySettingMethods(userName, falx);
        if (MapUtil.isNotEmpty(map)) {
            formData.put("jh", BoundaryFlowInteraction.visibleMethods(map)); // 仅返回时隐藏出力计划、调度结果，原保存逻辑不变
            order.add("jh");
        }


        //47.计算设置-获取水库断面的所有可选择的调度模式
        //对应方法：List<String> getAllDispatchMethods(String userName)
        //传入参数：用户名
        //返回格式：调度模式名集合

        List<String> nameSelect = hfWebService.getAllDispatchMethods(userName);

        return new Message().ok(666, "success").addData("formData", formData).addData("nameSelect", nameSelect).addData("order", order);
    }


    public static Message getForecastModification(JSONObject params) {

        //boolean setTimePeriods(String userName, String schemeTypeStr, int realCalcSpan, int forecastSpan,int hisRCSpan, int showHisSpan)
        //传入参数：用户名，方案类型，预热时段，预见期，校正时段，前延时段
        //返回格式：boolean型，如果设置成果，返回true，如果设置的数据不合理，返回false
        String userName = params.getString("userName");

        String falx = params.getString("falx");


        JSONObject timePeriods = params.getJSONObject("timeSetting");
        if (null != timePeriods) {
            Map<String, HFWindowSpnParam> map = new HashMap<>();

            Iterator iter = timePeriods.entrySet().iterator();

            while (iter.hasNext()) {

                Map.Entry entry = (Map.Entry) iter.next();

                String key = entry.getKey().toString();

                JSONObject value = timePeriods.getJSONObject(key);

                HFWindowSpnParam bean = JSONObject.parseObject(value.toJSONString(), HFWindowSpnParam.class);

                map.put(key, bean);

            }

            boolean flag = hfWebService.setTimePeriods(userName, falx, map);


        }


        //44.计算设置-进行模型方案设置
        //对应方法：boolean doAllModelSelect(String userName, String schemeTypeStr, Map<String, Map<String, Boolean>> selMap)
        //传入参数：用户名，方案类型，模型方案设置map
        //返回格式：boolean型，如果设置成功，返回true，如果出错，返回false


        JSONObject mx = params.getJSONObject("mx");

        if (null != mx) {
            Map<String, Map<String, Boolean>> mxMap = new HashMap<>();

            Iterator iter1 = mx.entrySet().iterator();

            while (iter1.hasNext()) {

                Map.Entry entry = (Map.Entry) iter1.next();

                String key = entry.getKey().toString();

                JSONObject value = mx.getJSONObject(key);

                Map<String, Boolean> bea = JSONObject.parseObject(value.toJSONString(), Map.class);

                mxMap.put(key, bea);

            }


            boolean mxFlag = hfWebService.doAllModelSelect(userName, falx, mxMap);

        }


        //46.计算设置-进行边界流量交互方法设置
        //对应方法：boolean doAllMethodSelect(String userName, String schemeTypeStr,Map<String, Map<String, Object>> methodListMap)
        //传入参数：用户名，方案类型，边界流量设置map
        //返回格式：boolean型，如果设置成功，返回true，如果出错，返回false

        JSONObject jh = params.getJSONObject("jh");
        if (null != jh) {
            Map<String, Map<String, Object>> jhMap = new HashMap<>();

            Iterator iter2 = jh.entrySet().iterator();

            while (iter2.hasNext()) {

                Map.Entry entry = (Map.Entry) iter2.next();

                String key = entry.getKey().toString();

                JSONObject value = jh.getJSONObject(key);

                Map<String, Object> bea = JSONObject.parseObject(value.toJSONString(), Map.class);

                jhMap.put(key, bea);

            }

            boolean jhFlag = hfWebService.doAllMethodSelect(userName, falx, jhMap);


        }


        //49.计算设置-设置当前预报方案类型下所有水库断面的水库调度配置
        //对应方法：boolean doAllSecDispatchConfigSet(String userName, String schemeTypeStr,
        //Map<String, Map<String, Object>> dispatchSetMap)
        //传入参数：用户名，方案类型名，水库调度配置map
        //返回格式：boolean型，如果设置成功，返回true，如果出错，返回false
        JSONObject dd = params.getJSONObject("dd");
        if (null != dd) {
            Map<String, Map<String, String>> ddMap = new HashMap<>();

            Iterator iter3 = dd.entrySet().iterator();

            while (iter3.hasNext()) {

                Map.Entry entry = (Map.Entry) iter3.next();

                String key = entry.getKey().toString();

                JSONObject value = dd.getJSONObject(key);

                Map<String, String> bea = JSON.parseObject(value.toJSONString(), Map.class);

                ddMap.put(key, bea);

            }

            boolean ddFlag = hfWebService.doAllSecDispatchConfigSet(userName, falx, ddMap);


        }


        return new Message().ok(666, "success");
    }

    public static Message getFloodAnalysisDefaultLevel(JSONObject params) {

        //51.获取承洪能力分析的默认水位
        //对应方法：public double getFloodAnalysisDefaultLevel(String userName, String reserviorName)
        //传入参数：用户名，水库名
        //返回格式：默认水位
        String userName = params.getString("userName");

        String reserviorName = params.getString("reserviorName");

        double value = hfWebService.getFloodAnalysisDefaultLevel(userName, reserviorName);


        return new Message().ok(666, "success").addData("waterLevel", value);
    }


    /**
     * 获取单元历史数据
     *
     * @param params
     * @return
     */
    private static Message getUnitData(JSONObject params) {

        //用户名
        String userName = params.getString("userName");

        //预报对象名
        String ybdx = params.getString("ybdx");

        //单元点号
        String unitId = params.getString("unitId");

        //步长
        int timeStep = params.getInteger("timeStep") == null ? 1 : params.getInteger("timeStep");

        List<JSONObject> tableHeader = JSONArray.parseArray("[{\"prop\": \"time\",\"label\": \"时间\"}]", JSONObject.class);

        List<JSONObject> tableData = new LinkedList<>();

        //Map<Calendar, Map<HFPreStation, String>> getUnitHisRainDataMap(String userName, String foreObjName,long unitId, int timeStep)
        //传入参数：用户名，预报对象名，单元点号，时间步长
        //返回格式：外层map的主键是时间，内层map的主键是雨量站，map的值是对应的面雨量历史值
        Map<Calendar, Map<HFPreStation, String>> map = hfWebService.getUnitHisRainDataMap(userName, ybdx, unitId, timeStep);

        //存属所有名称id  作为表头使用
        Map<String, String> header = new HashMap<>();

        for (Calendar calendar : map.keySet()) {

            String time = TimeUtil.CalendarToStringByFormat(calendar, "yyyy-MM-dd HH:mm:ss");

            Map<HFPreStation, String> v = map.get(calendar);

            JSONObject js = new JSONObject();
            js.put("time", time);

            for (HFPreStation hfPreStation : v.keySet()) {

                String name = hfPreStation.getName();

                String value = v.get(hfPreStation);

                String id = hfPreStation.getId();

                header.put(id.toString(), name);

                js.put(id.toString(), value);

            }
            tableData.add(js);

        }

        for (String str : header.keySet()) {

            String label = header.get(str);
            tableHeader.add(JSONObject.parseObject("{\"prop\": \"" + str + "\",\"label\": \"" + label + "\"}"));
        }


        return new Message().ok(666, "success").addData("tableHeader", tableHeader).addData("tableData", tableData);
    }


    /**
     * 获取某个单元的下的雨量站信息
     */
    public static Message getHistoryForecast(JSONObject params) {

        String type = params.getString("type");

        if (StrUtil.equals(type, "history")) {
            return getUnitData(params);
        } else {
            return getDataByForecast(params);
        }

    }

    public static Message basinSurfaceRainfall(JSONObject params) {

        List<JSONObject> tableHeader = JSONArray.parseArray("[{\"prop\": \"" + TIME_STYLE + "\",\"label\": \"" + typeMap.get("时间") + "\"}]", JSONObject.class);

        List<JSONObject> tableData = new ArrayList<>();

        String fanAn = params.getString("fanAn");

        Integer timeStep = params.getInteger("timeStep");

        boolean isMax = null == params.get("isMax") ? false : params.getBoolean("isMax");

        boolean hisOrForecast = params.getBoolean("hisOrForecast");

        String userName = params.getString("userName");
        RSTime.RSTimeType rsTimeType = getTimeKey(userName);

        //33.获取流域面雨量
        //对应方法：List<Map<String, Object>> getBasinRainDataList(String userName,String schemeName, int timeStep, boolean isMax,boolean hisOrForecast)
        //传入参数：用户名，预报方案名，时间步长，是否展示上下限，实况true还是预报
        //返回格式：如果是实况 time时间 v实测值  如果是预报  time时间  倾向值  上限值  下限值
        List<Map<String, Object>> mapValue = hfWebService.getBasinRainDataList(userName, fanAn, timeStep, isMax, hisOrForecast);

        //获取所有流域
        Map<String, String> map = mapValue.stream().collect(Collectors.toMap(x -> x.get("id").toString(), x -> (String) x.get("name"), (v1, v2) -> v2));

        //实测
        if (hisOrForecast) {

            for (String lo : map.keySet()) {

                tableHeader.add(JSONObject.parseObject("{\"prop\": \"" + lo + "\",\"label\": \"" + map.get(lo) + "\"}"));

            }

            for (Map<String, Object> ma : mapValue) {

                Calendar calendar = (Calendar) ma.get("time");

                String time = DataTransferUtil.CalendarToString(calendar, rsTimeType, RSTime.RSTimeFormat.LINE);

                String id = ma.get("id").toString();

                JSONObject jsonObject = JSONObject.parseObject("{\"" + TIME_STYLE + "\":\"" + time + "\",\"" + id + "\":" + ma.get("v") + ",\"id\": \"" + id + "\"}");

                tableData.add(jsonObject);

            }

        } else {

            //按照流域分组
            Map<String, List<Map<String, Object>>> value = mapValue.stream().collect(Collectors.groupingBy(x -> x.get("id").toString()));

            for (String lo : value.keySet()) {

                //表头的tr
                JSONObject tr = JSONObject.parseObject("{\"label\": \"" + map.get(lo) + "\"}");

                List<Map<String, Object>> list = value.get(lo);

                Set<JSONObject> set = new HashSet<>();

                for (Map<String, Object> va : list) {

                    //一行的表格数据
                    JSONObject js = new JSONObject();

                    Calendar calendar = (Calendar) va.get("time");

                    String time = TimeUtil.CalendarToStringByFormat(calendar, "yyyy-MM-dd HH:mm:ss");

                    js.put(TIME_STYLE, time);

                    //1:倾向值,2:上限值,3:下限值
                    if (null != va.get("倾向值")) {
                        JSONObject td3 = new JSONObject();
                        td3.put("label", "倾向值");
                        td3.put("showName", "倾向值");
                        td3.put("prop", "1");
                        td3.put("dataType", 1);

                        set.add(td3);

                        js.put("1", va.get("倾向值"));
                    }
                    //1:倾向值,2:上限值,3:下限值
                    if (null != va.get("上限值")) {
                        JSONObject td3 = new JSONObject();
                        td3.put("label", "上限值");
                        td3.put("showName", "上限值");
                        td3.put("prop", "2");
                        td3.put("dataType", 2);

                        set.add(td3);

                        js.put("2", va.get("上限值"));
                    }
                    //1:倾向值,2:上限值,3:下限值
                    if (null != va.get("下限值")) {
                        JSONObject td3 = new JSONObject();
                        td3.put("label", "下限值");
                        td3.put("showName", "下限值");
                        td3.put("prop", "3");
                        td3.put("dataType", 3);
                        set.add(td3);

                        js.put("3", va.get("下限值"));
                    }

                    js.put("id", va.get("id"));
                    tableData.add(js);


                }

                tr.put("children", set);

                tableHeader.add(tr);

            }


        }


        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("tableHeader", tableHeader).addData("tableData", tableData);
    }


    public static Message updateSurfaceRainfall(JSONObject params) {

        //35.修改流域面雨量
        //对应方法：boolean modifyBasinRainData(String userName, Map<Long, List<Map<String, Object>>>dataList, int timeStep, boolean hisOrForecast)
        //传入参数：用户名，修改数据（“time”:Calendar,"v":double,"dataType":int），时间步长，实况还是预报
        //返回格式：修改成功返回true

        String userName = params.getString("userName");

        List<JSONObject> list = JSONArray.parseArray(params.getJSONArray("data").toJSONString(), JSONObject.class);

        int timeStep = params.getInteger("timeStep");

        boolean hisOrForecast = params.getBoolean("hisOrForecast");

        Map<String, List<Map<String, Object>>> dataList = new HashMap<>();

        //实测
        if (hisOrForecast) {

            dataList = list.stream().map(x -> {

                Calendar calendar = TimeUtil.strToCalendarByFormat(x.getString(TIME_STYLE), 99);

                Map<String, Object> map = new HashMap<>();

                map.put("time", calendar);

                map.put("v", Double.valueOf(x.get("v").toString()));

                map.put("id", x.get("id"));

                return map;

            }).collect(Collectors.groupingBy(x -> x.get("id").toString()));

        } else {

            for (JSONObject js : list) {

                String id = js.getString("id");

                Calendar calendar = TimeUtil.strToCalendarByFormat(js.getString(TIME_STYLE), 99);

                for (String key : js.keySet()) {

                    if (!StrUtil.equals("id", key) && !StrUtil.equals(TIME_STYLE, key) && !StrUtil.equals("dataType", key)) {

                        Map<String, Object> objectMap = new HashMap<>();

                        objectMap.put("time", calendar);

                        objectMap.put("v", js.getDouble(key));

                        objectMap.put("dataType", js.getIntValue("dataType"));


                        if (null == dataList.get(id)) {

                            List<Map<String, Object>> ls = new ArrayList<>();

                            ls.add(objectMap);

                            dataList.put(id, ls);

                        } else {

                            List<Map<String, Object>> ls = dataList.get(id);

                            ls.add(objectMap);

                        }

                    }

                }


            }

        }


        boolean flag = hfWebService.modifyBasinRainData(userName, dataList, timeStep, hisOrForecast);


        if (flag) {
            return new Message().ok(HttpStatus.HTTP_OK, "success");
        }

        return new Message().error(HttpStatus.HTTP_INTERNAL_ERROR, "error");

    }

    public static Message calculateTraffic(JSONObject params) {
//        48.获取当前流域下所有单元的计算流量
//        对应方法：Map<Calendar, Map<HFForeObj, Map<HFSchUnit, String>>> getUnitCalcFlowMap(String userName, int timeStep, boolean hisOrForecast)
//        传入参数：用户名，展示步长，实况还是预报
//        返回格式：外层map的主键是时间，中间层map的主键是预报对象，内层map的主键是单元对象，值是计算流量值，单元对象有getid方法跟getName方法

        String userName = params.getString("userName");

        String fanAn = params.getString("fanAn");

        Integer timeStep = params.getInteger("timeStep");

        boolean hisOrForecast = params.getBoolean("hisOrForecast");

        Map<Calendar, Map<HFForeObj, Map<HFSchUnit, String>>> map = hfWebService.getUnitCalcFlowMap(userName, fanAn, timeStep, hisOrForecast);


        return getTableDate(map);
    }

    public static Message waterDeficiency(JSONObject params) {

        //47.获取当前流域下所有单元的土壤缺水量
        //对应方法：Map<Calendar, Map<HFForeObj, Map<HFSchUnit, String>>> getSoilWaterDeficitDataMap(String userName,int timeStep, boolean hisOrForecast)
        //传入参数：用户名，展示步长，实况还是预报
        //返回格式：外层map的主键是时间，中间层map的主键是预报对象，内层map的主键是单元对象，值是土壤缺水量值，单元对象有getid方法跟getName方法

        String userName = params.getString("userName");

        String fanAn = params.getString("fanAn");

        Integer timeStep = params.getInteger("timeStep");

        boolean hisOrForecast = params.getBoolean("hisOrForecast");

        Map<Calendar, Map<HFForeObj, Map<HFSchUnit, String>>> map = hfWebService.getSoilWaterDeficitDataMap(userName, fanAn, timeStep, hisOrForecast);


        return getTableDate(map);

    }


    public static Message getTableDate(Map<Calendar, Map<HFForeObj, Map<HFSchUnit, String>>> map) {

        List<JSONObject> tableData = new LinkedList<>();

        Set<JSONObject> tableHeader = new LinkedHashSet<>();

        JSONObject object = new JSONObject();

        object.put("prop", "Time");

        object.put("label", "时间");

        tableHeader.add(object);

        for (Calendar key : map.keySet()) {
            //将Calendar转string
            String time = TimeUtil.CalendarToStringByFormat(key, "yyyy-MM-dd HH:mm:ss");

            Map<HFForeObj, Map<HFSchUnit, String>> value = map.get(key);

            JSONObject js = new JSONObject();

            js.put("Time", time);


            for (HFForeObj hFForeObj : value.keySet()) {

                //添加表头数据
                JSONObject tr = new JSONObject();

                tr.put("label", hFForeObj.getName());


                Map<HFSchUnit, String> v = value.get(hFForeObj);


                Set<JSONObject> set = new LinkedHashSet<>();

                for (HFSchUnit hfSchUnit : v.keySet()) {

                    JSONObject td = new JSONObject();
                    td.put("label", hfSchUnit.getName());
                    td.put("prop", hfSchUnit.getId() + "");
                    td.put("topLabel", hFForeObj.getName());
                    td.put("showName", hFForeObj.getName());
                    set.add(td);

                    String d = v.get(hfSchUnit);

                    js.put(hfSchUnit.getId() + "", d);
                }

                tr.put("children", set);

                tableHeader.add(tr);
            }
            tableData.add(js);


        }

        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("tableHeader", tableHeader).addData("tableData", tableData);
    }

    /**
     * 根据单元id获取单元下的所有预测的数据
     *
     * @param params
     * @return
     */
    private static Message getDataByForecast(JSONObject params) {

        //获取
        String userName = params.getString("userName");

        String fanAn = params.getString("fanAn");

        Integer timeStep = params.getInteger("timeStep");

        timeStep = null == timeStep ? 1 : timeStep;

        //预报对象名
        String ybdx = params.getString("ybdx");

        //单元点号
        String unitId = params.getString("unitId");

        //是否展示上下线
        boolean isMax = null == params.getBoolean("isMax") ? false : params.getBoolean("isMax");

        Map<String, String> keyValue = new HashMap<>();

        keyValue.put("倾向值", "v0");
        keyValue.put("上限值", "v1");
        keyValue.put("下限值", "v2");

        List<JSONObject> tableHeader = JSONArray.parseArray("[{\"prop\": \"time\",\"label\": \"时间\"},{\"prop\":\"v0\",\"label\":\"倾向值\"}," +
                "{\"prop\":\"v1\",\"label\":\"上限值\"},{\"prop\":\"v2\",\"label\":\"下限值\"}]", JSONObject.class);

        //用户名，预报对象名，单元点号，时间步长
        Map<Calendar, Map<String, String>> map = hfWebService.getUnitForeRainDataMap(userName, fanAn, ybdx, unitId, timeStep, isMax);

        List<JSONObject> tableData = new LinkedList<>();

        for (Calendar calendar : map.keySet()) {

            String time = TimeUtil.CalendarToStringByFormat(calendar, "yyyy-MM-dd HH:mm:ss");

            JSONObject js = new JSONObject();

            js.put("time", time);

            Map<String, String> v = map.get(calendar);

            for (String str : v.keySet()) {

                String value = v.get(str);

                String key = keyValue.get(str);

                js.put(key, value);

            }

            tableData.add(js);
        }

        return new Message().ok(666, "success").addData("tabelHeader", tableHeader).addData("tableData", tableData);


    }

    /**
     * 修改某些单元的预报雨量
     *
     * @param params
     * @return
     */
    public static Message updateByUnitData(JSONObject params) throws Exception {

        //用户名
        String userName = params.getString("userName");

        RSTime.RSTimeType rsTimeType = FloodResults.getTimeKey(userName);

        //预报对象名
        String ybdx = params.getString("ybdx");

        //步长
        int timeStep = null == params.getInteger("timeStep") ? 1 : params.getInteger("timeStep");

        List<JSONObject> data = JSONArray.parseArray(params.getJSONArray("data").toJSONString(), JSONObject.class);

        Map<String, List<Map<String, Object>>> dataList = new HashMap<>();

        int dataType = 1;

        for (int i = 0; i < data.size(); i++) {

            JSONObject js = data.get(i);

            Calendar time = DataTransferUtil.stringToCalendar(js.getString(TIME_STYLE), rsTimeType, RSTime.RSTimeFormat.LINE);

            Double v = js.getDouble("v");

            String unitId = js.getString("id");

            dataType = null == js.getInteger("dataType") ? 1 : js.getInteger("dataType");

            Map<String, Object> vMap = new HashMap<>();

            vMap.put("time", time);
            vMap.put("v", v);
            vMap.put("dataType", dataType);

            if (null == dataList.get(unitId)) {

                List<Map<String, Object>> mapList = new ArrayList<>();

                mapList.add(vMap);

                dataList.put(unitId, mapList);

            } else {

                List<Map<String, Object>> mapList = dataList.get(unitId);

                mapList.add(vMap);

            }

        }


        //36.修改某个单元的预报雨量
        //对应方法：boolean modifyUnitForeRainData(String userName, Map<Long, List<Map<String, Object>>> dataList，int timeStep)
        //传入参数：用户名，修改数据（“time”:Calendar,"v":double,"dataType":int），时间步长
        //返回格式：修改成功返回true

        boolean flag = hfWebService.modifyUnitForeRainData(userName, dataList, timeStep);

        return new Message().ok(HttpStatus.HTTP_OK, "success");
    }


    /**
     * 修改某些单元的预报雨量
     *
     * @param params
     * @return
     */
    public static Message modifyRegionForeRainData(JSONObject params) throws Exception {

        //用户名
        String userName = params.getString("userName");

        //预报对象名
        String ybdx = params.getString("ybdx");

        //步长
        int timeStep = null == params.getInteger("timeStep") ? 1 : params.getInteger("timeStep");

        List<JSONObject> data = JSONArray.parseArray(params.getJSONArray("data").toJSONString(), JSONObject.class);

        Map<String, List<Map<String, Object>>> dataList = new HashMap<>();

        int dataType = 1;

        RSTime.RSTimeType rsTimeType = getTimeKey(userName);

        for (int i = 0; i < data.size(); i++) {

            JSONObject js = data.get(i);

            Calendar time = DataTransferUtil.stringToCalendar(js.getString(TIME_STYLE), rsTimeType, RSTime.RSTimeFormat.LINE);

            Double v = js.getDouble("v");

            String unitId = js.getString("id");

            dataType = js.getInteger("dataType");

            Map<String, Object> vMap = new HashMap<>();

            vMap.put("time", time);
            vMap.put("v", v);
            vMap.put("dataType", dataType);
            if (null == dataList.get(unitId)) {

                List<Map<String, Object>> mapList = new ArrayList<>();

                mapList.add(vMap);

                dataList.put(unitId, mapList);

            } else {

                List<Map<String, Object>> mapList = dataList.get(unitId);

                mapList.add(vMap);

            }


        }

        //37.修改某个区间的预报雨量
        //对应方法：boolean modifyRegionForeRainData(String userName, Map<Long, List<Map<String, Object>>> dataList，int timeStep)
        //传入参数：用户名，修改数据（“time”:Calendar,"v":double,"dataType":int），时间步长
        //返回格式：修改成功返回true

        if (wholeRegionMapRainfallEnabled) {
            HydroForecastObj forecastObj = hfWebService.forecastMap.get(userName);
            if (forecastObj == null) throw new IllegalStateException("预报会话已失效，请重新初始化后修改降雨");
            if (timeStep <= 0) throw new IllegalArgumentException("降雨时间步长必须大于0");
            HFScheme scheme = forecastObj.getDoc().getSchemeRef(forecastObj.getRunConSet().getSchemeType());
            dataList = WholeRegionMapRainfall.expandEdits(dataList, scheme.initAllForeObjList());
        }
        boolean flag = hfWebService.modifyRegionForeRainData(userName, dataList, timeStep);
        if (wholeRegionMapRainfallEnabled && !flag) {
            throw new IllegalStateException("大区间降雨保存失败，请检查预报会话后重试");
        }

        return new Message().ok(666, "success");
    }


    //表头第一列
    private static JSONObject getFirstTd() {

        JSONObject js = new JSONObject();
        js.put("label", "水库调度");
        List<JSONObject> thirdList = new ArrayList<>();
        JSONObject third = new JSONObject();
        third.put("label", "数据类型");
        third.put("prop", "Time");
        thirdList.add(third);
//        JSONObject sencond = new JSONObject();
//        sencond.put("label", "调度方式");
//        sencond.put("children", thirdList);
//        List<JSONObject> sencondList = new ArrayList<>();
//        sencondList.add(sencond);
//        js.put("children", sencondList);
        js.put("children", thirdList);
        return js;
    }


    public static Message reservoirInteraction(JSONObject params) {

        Map<String, Object> result = new HashMap<>();

        //对应方法：Map<Calendar, Map<String, Double>> getReservoirDataList(String serName,String foreObjName, String sectionName)
        //传入参数：用户名，预报对象名、断面名
        //返回格式：外层主键是时间，内层map主键是数据的名称如流量、水位，值是对应的数值

        String userName = params.getString("userName");

        //流域
        String ly = params.getString("ly");

        //预报对象
        List<Map> ybdx = JSONArray.parseArray(params.getJSONArray("dx").toJSONString(), Map.class);

        //方案类型
        String falx = params.getString("falx");

        //判断是否存在调度模式，如果存在先修改调度模式，在获取数据
        String ddms = params.getString("ddms");

        Map<String, Map<String, String>> dd = hfWebService.getDispatchSettingMap(userName, falx); //4


        List<String> hfList = new ArrayList<>();

        //7.根据流域下断面名称获取断面对象
        //对应方法：HFSection getSectionObjByName(String userName, String basinName, String foreObjName, String sectionName)
        //传入参数：用户名，流域名，预报对象名，断面名
        //返回格式：断面对象

        for (int i = 0; i < ybdx.size(); i++) {

            Map<String, List<String>> map = ybdx.get(i);

            for (String str : map.keySet()) {

                hfList.add(str);

                //判断是否存在调度模式，如果存在先修改调度模式，在获取数据
                if (StrUtil.isNotBlank(ddms)) {

                    Map<String, String> objectMap = dd.get(str);

                    objectMap.put("调度模式", ddms);

                    hfWebService.doAllSecDispatchConfigSet(userName, falx, dd);

                }

//                List<String> list = map.get(str);

//                for (int j = 0; j < list.size(); j++) {
//
//                    HFSection hfSection = hfWebService.getSectionObjByName(userName, str, "洪水预报方案", list.get(j));
//
//                    hfList.add(hfSection.getName());
//                }

            }
        }

        boolean isLimit = null == params.getBoolean("isLimit") ? false : params.getBoolean("isLimit");


        //28.水库调度交互-获取水库断面未来的出库流量或者是水位序列以及对应的限制条件
        //对应方法：List<Map<String, Object>> getReservoirDataList(String serName,List<HFSection> sectionList, Boolean isLimit)
        //传入参数：用户名、断面集合、是否展示限制值
        //返回格式：map的list,每一个map的主键是对象的名称，值是对应的对象
        List<Map<String, Object>> listMap = hfWebService.getReservoirDataList(userName, hfList, isLimit);

        //表头数据
        List<JSONObject> tableHeader = new ArrayList<>();

        tableHeader.add(getFirstTd());

        //表格数据
        List<JSONObject> tableData = new ArrayList<>();


        Map<String, Map<String, Object>> data = new HashMap<>();

        for (int i = 0; i < listMap.size(); i++) {

            Map<String, Object> map = listMap.get(i);

            //第一行表头
            JSONObject tr = new JSONObject();
            tr.put("label", map.get("水库对象"));

            String[] trArr = (String[]) map.get("表头");

            //表头map
            Map<String, String> trMap = new HashMap<>();

            //可编辑列
            String[] editTr = (String[]) map.get("可编辑列");

            String[] shuxing = (String[]) map.get("表头属性");

            //第三行
            List<JSONObject> trThree = new ArrayList<>();
            if (ArrayUtils.isNotEmpty(trArr)) {
                for (int j = 0; j < trArr.length; j++) {
                    JSONObject jsonObject = new JSONObject();

                    String label = trArr[j];

                    jsonObject.put("label", label + "(" + map.get("单位") + ")");
                    jsonObject.put("showName", label);
                    jsonObject.put("prop", map.get("水库对象") + label);
                    jsonObject.put("type", map.get("type"));
                    jsonObject.put("attribute", shuxing[j]);
                    jsonObject.put("statisticType", map.get("统计类型"));
                    jsonObject.put("sericesType", map.get("图形类型"));
                    jsonObject.put("sdcsw", map.get("时段初水位"));
                    jsonObject.put("unit", map.get("单位"));
                    jsonObject.put("serieColor", map.get("系列颜色"));

                    //用于为数据赋值“v0”v1。。。。
                    trMap.put(trArr[j], map.get("水库对象") + label);

                    //判断是否是可编辑列
                    if (ArrayUtil.isNotEmpty(editTr) && ArrayUtil.indexOf(editTr, label) != -1) {
                        jsonObject.put("edit", true);
                    } else {
                        jsonObject.put("edit", false);
                    }
                    trThree.add(jsonObject);


                }
            }


            //第二行
//            JSONObject trTwo = new JSONObject();
//            trTwo.put("label", map.get("调度方式"));
//            trTwo.put("children", trThree);
//
//            List<JSONObject> trTwoList = new ArrayList<>();
//
//            trTwoList.add(trTwo);
            tr.put("children", trThree);
            tableHeader.add(tr);


            if (null != map.get("数据")) {
                Map<Calendar, Map<String, String>> trData = (Map) map.get("数据");

                for (Calendar calendar : trData.keySet()) {

                    String time = TimeUtil.CalendarToString(calendar, DateFormatter.SECOND_FORMATTER);

                    Map<String, String> inside = trData.get(calendar);

                    Map<String, Object> inData = new HashMap<>();

                    for (String str : inside.keySet()) {

                        String prop = trMap.get(str);

                        String v = inside.get(str);

                        inData.put(prop, v);

                    }

                    if (null == data.get(time)) {
                        data.put(time, inData);
                    } else {

                        Map<String, Object> jj = data.get(time);

                        jj.putAll(inData);

                    }


                }

            }


        }

        //Map<String, Map<String, Object>> data
        for (String str : data.keySet()) {

            Map<String, Object> objectMap = data.get(str);

            JSONObject jsonObj = JSONObject.parseObject(JSON.toJSONString(objectMap));

            jsonObj.put("Time", str);

            tableData.add(jsonObj);

        }

        tableData = tableData.stream().sorted(Comparator.comparing(x -> DateUtil.parse(x.getString("Time"), "yyyy-MM-dd HH:mm:ss").getTime())).collect(Collectors.toList());
        result.put("tableHeader", tableHeader);
        result.put("tableData", tableData);

        List<String> nameSelect = hfWebService.getAllDispatchMethods(userName);

        result.put("nameSelect", nameSelect);

        return new Message().ok(666, "success")
                .addData("data", result);


    }


    public static Message updateInitialWater(JSONObject params) {

        //39.水库调度交互-修改水库断面时段初水位
        //对应方法：boolean modifyReservoirBeginLevel(String userName, String foreObjName, String sectionName,
        //			double periodBeginLevel)
        //传入参数：用户名，预报对象名、断面名、水位值
        //返回格式：如果设置成功返回true，否则返回false

        String userName = params.getString("userName");
        String ybdx = params.getString("ybdx");
        String dm = params.getString("dm");

        double periodBeginLevel = params.getDouble("periodBeginLevel");

        boolean flag = hfWebService.modifyReservoirBeginLevel(userName, ybdx, dm, periodBeginLevel);

        if (flag) {
            return new Message().ok(666, "success");
        }

        return new Message().error(333, "error");
    }

    public static Message updateReservoirInteraction(JSONObject params) {

        String userName = params.getString("userName");


        List<JSONObject> dataList = JSONArray.parseArray(params.getJSONArray("data").toJSONString(), JSONObject.class);

        for (int i = 0; i < dataList.size(); i++) {

            JSONObject js = dataList.get(i);

            String foreObjName = js.getString("ybdx"); //预报对象

            String sectionName = js.getString("dm"); //断面

            List<JSONObject> list = JSONArray.parseArray(js.getJSONArray("data").toJSONString(), JSONObject.class);

            //27.水库调度交互-修改水库断面未来出库或者水位数据
            //对应方法：boolean modifyReservoirDataList(String userName, String foreObjName, String sectionName,Map<Calendar, Map<String, Double>> dataListMap)
            //传入参数：用户名，预报对象名、断面名、修改的数据map，格式与上接口一致
            //返回格式：如果设置成功返回true，否则返回false

            list.forEach(x -> {

                Calendar calendar = TimeUtil.strToCalendar(x.getString(TIME_STYLE), "99");

                Map<String, Double> value = new HashMap<>();

                Iterator iter = x.entrySet().iterator();
                while (iter.hasNext()) {
                    Map.Entry entry = (Map.Entry) iter.next();

                    String key = entry.getKey().toString();

                    if (!StringUtils.equalsIgnoreCase(key, TIME_STYLE) && NumberUtils.isNumeric(entry.getValue().toString())) {
                        value.put(key, Double.parseDouble(entry.getValue().toString()));
                    }

                }

                Map<Calendar, Map<String, Double>> dataListMap = new HashMap<>();

                dataListMap.put(calendar, value);

                boolean flag = hfWebService.modifyReservoirDataList(userName, foreObjName, sectionName, dataListMap);


            });
        }


        //获取水位
        Double periodBeginLevel = params.getDouble("periodBeginLevel");

        if (null != periodBeginLevel) {

            //获取断面
            String dm = params.getString("name");

            //获取预报对象
            String ybdx = params.getString("dx");

            hfWebService.modifyReservoirBeginLevel(userName, ybdx, dm, periodBeginLevel.doubleValue());
        }


        return new Message().ok(666, "success");
    }


    public static Message floodSetMode(JSONObject params) {
        //40.设置单个断面的水库调度模式
        //对应方法：boolean doSingleSecDispatchConfigSet(String userName, String foreObjName, String secName,
        //			Map<String, String> singleSecMap)
        //传入参数：用户名，预报对象名，断面名，水库调度设置信息
        //返回格式：boolean型，设置成功是true

        String userName = params.getString("userName");

        //预报对象名
        String foreObjName = params.getString("dx");

        //断面名
        String sectionName = params.getString("name");

        JSONObject jsonObject = params.getJSONObject("singleSecMap");

        Map<String, String> singleSecMap = JSONObject.parseObject(JSON.toJSONString(jsonObject), Map.class);

        boolean flag = hfWebService.doSingleSecDispatchConfigSet(userName, foreObjName, sectionName, singleSecMap);

        if (flag) {
            return new Message().ok(666, "success");
        }

        return new Message().error(333, "error");
    }


    public static Message regulation(JSONObject params) {

        //获取指定预报对象集合下的所有水库断面集合
        //对应方法：Map<HFSection, String> getAllReservoirSecMap(String userName, String schemeTypeStr, String basinName,List<String> foreObjNameList)           
        //传入参数：用户名，方案类型名，流域名，预报对象名称集合
        //返回格式：主键是断面对象，值是对应的预报对象名

        String userName = params.getString("userName");

        //方案类型名
        String falx = params.getString("falx");

        //流域
        String ly = params.getString("ly");

        //预报对象名称集合
        List<String> ybdx = JSONArray.parseArray(params.getJSONArray("ybdx").toJSONString(), String.class);

        Map<HFSection, String> map = hfWebService.getAllReservoirSecMap(userName, falx, ly, ybdx);

        //组装断面名称
        List<String> treeName = new LinkedList<>();

        List<HFSection> hfSectionList = new LinkedList<>();

        for (HFSection hfSection : map.keySet()) {
            treeName.add(hfSection.getName());
            hfSectionList.add(hfSection);
        }

        //根据断面名称获取数据
        //24.获取水库断面对应的时间序列
        //对应方法：Map<HFSection, String> getAllReservoirSecMap(String userName, String schemeTypeStr, String basinName,List<String> foreObjNameList)           
        //传入参数：用户名，方案类型名，流域名，预报对象名称集合
        //返回格式：主键是断面对象，值是对应的预报对象名

        Object[] mapData = hfWebService.getAllReservoirDataMap(userName, hfSectionList);

        List<Map> list = (List) mapData[0];

        Map<Calendar, Map<String, Double>> vMap = (Map) mapData[1];

        List<JSONObject> tableHeader = new LinkedList<>();

        List<JSONObject> tableData = new LinkedList<>();

        JSONObject json = new JSONObject();
        json.put("prop", "time");
        json.put("label", "时间");
        tableHeader.add(json);

        Map<String, String> tableMap = new HashMap<>();

        for (int i = 0; i < list.size(); i++) {

            Map<String, String> lMap = list.get(i);

            JSONObject js = new JSONObject();

            //断面名
            String dmName = lMap.get("断面名");

            String prop = ("v" + i);

            tableMap.put(dmName, prop);

            js.put("label", dmName);

            //数据类型
            List<JSONObject> childJS1 = JSONArray.parseArray("[{\"label\":\"" + lMap.get("数据类型") + "\",\"prop\":\"" + prop + "\"}]", JSONObject.class);

            //调度类型
            List<JSONObject> childJS = JSONArray.parseArray("[{\"label\":\"" + lMap.get("调度类型") + "\",\"children\":" + childJS1 + "}]", JSONObject.class);

            js.put("children", childJS);

            tableHeader.add(js);

        }


        for (Calendar calendar : vMap.keySet()) {

            String time = TimeUtil.CalendarToString(calendar, DateFormatter.SECOND_FORMATTER);

            Map<String, Double> valueMap = vMap.get(calendar);

            JSONObject jsonObject = new JSONObject();

            jsonObject.put("time", time);

            for (String str : valueMap.keySet()) {

                String prop = tableMap.get(str);

                jsonObject.put(prop, valueMap.get(str));

            }

            tableData.add(jsonObject);
        }


        tableData = tableData.stream().sorted(Comparator.comparing(x -> DateUtil.parse(x.getString("time"), "yyyy-MM-dd HH:mm:ss").getTime())).collect(Collectors.toList());

        return new Message().ok(666, "success").addData("tableData", tableData).addData("tableHeader", tableHeader).addData("tree", treeName);
    }


    public static Message updateModifyRainfall(JSONObject params) {

        String userName = params.getString("userName");

        //类型
        String type = params.getString("type");
        //预报对象
        String ybdx = params.getString("ybdx");
        //方案名称
        String modelSchName = params.getString("modelSchName");
        //小时累计
        int timeStep = params.getInteger("timeStep");

        //[{"Time":"2023-08-28 12:00:00","unitId":"110302","v":"11"}]
        List<JSONObject> list = JSONArray.parseArray(params.getJSONArray("data").toJSONString(), JSONObject.class);

        Map<String, Map<Calendar, Double>> allDataMap = new HashMap<>();

        for (JSONObject js : list) {

            String id = js.getString("id");

            Double v = js.getDouble("v");

            String time = js.getString("Time");

            Calendar calendar = TimeUtil.sectionName(time, DateFormatter.SECOND_FORMATTER);

            Map<Calendar, Double> map = new HashMap<>();

            map.put(calendar, v);

            if (null == allDataMap.get(id)) {
                allDataMap.put(id, map);
            } else {

                Map<Calendar, Double> m = allDataMap.get(id);

                m.putAll(map);

            }


        }

        boolean flag = false;

        //面雨量
        if (StrUtil.equals(type, "areaRainfall")) {

            //修改面雨量 modifyHisUnitRainData
            //  userName:用户名称, foreObjName：预报对象名, modelName：方案名称, Map<Long, Map<Calendar, Double>> allDataMap：数据, int timeStep：
            flag = hfWebService.modifyHisUnitRainData(userName, allDataMap, timeStep);
        }
        //雨量站
        else if (StrUtil.equals(type, "prestationl")) {
            //修改雨量站 modifyHisPreRainData
            flag = hfWebService.modifyHisPreRainData(userName, allDataMap, timeStep);
        }
        //24.修改历史区间面雨量
        else if (StrUtil.equals(type, "historicalRainfall")) {
            flag = hfWebService.modifyHisRegionRainData(userName, allDataMap, timeStep);
        }


        if (flag) {
            return new Message().ok(666, "success");
        }


        return new Message().error(333, "error");

    }


    public static Message getPreStationListByUnit(JSONObject params) {

        //26.获取单元下的所有雨量站
        //对应方法：List<HFPreStation> getPreStationListByUnit(String userName, String foreObjName, Long unitId)
        //传入参数：用户名，预报对象名，单元点号
        //返回格式：HFPreStation对象集合，其中HFPreStation对象有getId方法与getName方法

        String userName = params.getString("userName");

        String ybdx = params.getString("ybdx");

        String unitId = params.getString("unitId");

        List<HFPreStation> list = hfWebService.getPreStationListByUnit(userName, ybdx, unitId);

        List<JSONObject> result = new ArrayList<>();

        for (HFPreStation hfPreStation : list) {

            JSONObject js = new JSONObject();

            js.put("id", hfPreStation.getId());

            js.put("name", hfPreStation.getName());

            result.add(js);

        }


        return new Message().ok(666, "success").addData("content", result);
    }


    public static Message getAllRegionForeRainMap(JSONObject params) {

        String userName = params.getString("userName");

        String ly = params.getString("ly");

        String fanAn = params.getString("fanAn");

        int timeStep = params.getInteger("timeStep") == null ? 1 : params.getInteger("timeStep");

        //是否展示上下线
        boolean isMax = null == params.getBoolean("isMax") ? false : params.getBoolean("isMax");

        //单元id
        String unitId = params.getString("unitId");
        //32.获取某个流域下所有区间的面预报降雨序列
        //对应方法：Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Map<String, Double>>>> getAllRegionForeRainMap(String userName,String basinName, int timeStep, boolean isMax)
        //传入参数：用户名，流域名，时间步长（若大于1则展示多个时段累计值），是否展示上下限
        //返回格式：外层map的主键是时间，内层map的主键是数值的类型，map的值是对应的预报降雨值

        Map<Calendar, Map<HFForeObj, Map<HFSchRegion, Map<String, Double>>>> map = hfWebService.getAllRegionForeRainMap(userName, fanAn, timeStep, isMax);
        if (wholeRegionMapRainfallEnabled) map = WholeRegionMapRainfall.forecast(map);

        List<JSONObject> tableData = new LinkedList<>();

        Set<JSONObject> tableHeader = new LinkedHashSet<>();

        JSONObject object = new JSONObject();

        object.put("prop", TIME_STYLE);

        object.put("label", "时间");

        tableHeader.add(object);

        RSTime.RSTimeType rsTimeType = getTimeKey(userName);


        for (Calendar calendar : map.keySet()) {
            //将Calendar转string
            String time = DataTransferUtil.CalendarToString(calendar, rsTimeType, RSTime.RSTimeFormat.LINE);

            JSONObject js = new JSONObject();

            js.put(TIME_STYLE, time);

            Map<HFForeObj, Map<HFSchRegion, Map<String, Double>>> mapOne = map.get(calendar);

            for (HFForeObj hFForeObj : mapOne.keySet()) {

                //添加表头数据
                JSONObject tr = new JSONObject();

                tr.put("label", hFForeObj.getName());

                Map<HFSchRegion, Map<String, Double>> v = mapOne.get(hFForeObj);

                Set<JSONObject> set = new LinkedHashSet<>();

                for (HFSchRegion hfSchRegion : v.keySet()) {

                    if (null != unitId && !StrUtil.equals(hfSchRegion.getId(), unitId)) {

                        continue;
                    }
                    Map<String, Double> va = v.get(hfSchRegion);

//                    Long preStaForeID = hfSchRegion.getUnitPrepRegion().getPreStaForeID(); //倾向值
//                    Long preStaMaxForeID = hfSchUnit.getUnitPrepRegion().getPreStaMaxForeID();//上限值
//                    Long preStaMinForeID = hfSchUnit.getUnitPrepRegion().getPreStaMinForeID();//下限

                    JSONObject p = new JSONObject();
                    p.put("label", hfSchRegion.getName());
                    p.put("topLabel", hFForeObj.getName());
                    JSONArray array = new JSONArray();


                    //1:倾向值,2:上限值,3:下限值
                    if (null != va.get("下限值")) {
                        JSONObject td3 = new JSONObject();
                        td3.put("label", "下限值");
                        td3.put("showName", hfSchRegion.getName());
                        td3.put("prop", hfSchRegion.getId() + "01");
                        td3.put("dataType", 3);
                        td3.put("ybdx", hFForeObj.getName());
                        td3.put("unitId", hfSchRegion.getId());
                        array.add(td3);

                        js.put(hfSchRegion.getId() + "01", va.get("下限值"));
                    }


                    if (null != va.get("倾向值")) {
                        JSONObject td1 = new JSONObject();
                        td1.put("label", "倾向值");
                        td1.put("showName", hfSchRegion.getName());
                        td1.put("prop", hfSchRegion.getId());
                        td1.put("dataType", 1);
                        td1.put("ybdx", hFForeObj.getName());
                        td1.put("unitId", hfSchRegion.getId());
                        array.add(td1);
                        js.put(hfSchRegion.getId() + "", va.get("倾向值"));

                    }

                    if (null != va.get("上限值")) {
                        JSONObject td2 = new JSONObject();
                        td2.put("label", "上限值");
                        td2.put("showName", hfSchRegion.getName());
                        td2.put("dataType", 2);
                        td2.put("prop", hfSchRegion.getId() + "02");
                        td2.put("ybdx", hFForeObj.getName());
                        td2.put("unitId", hfSchRegion.getId());
                        array.add(td2);

                        js.put(hfSchRegion.getId() + "02", va.get("上限值"));

                    }

                    p.put("children", array);
                    set.add(p);


                }

                tr.put("children", set);

                tableHeader.add(tr);
            }
            tableData.add(js);


        }


        return new Message().ok(666, "success").addData("tableHeader", tableHeader).addData("tableData", tableData);
    }

    public static Message getAllSecForeStaticMap(JSONObject params) {

        //对应方法：List<Map<String, Object>> getAllSecForeStaticMap(String userName, String basinName, List<Integer> typeList,boolean onlyOutSec)
        //传入参数：用户名，流域名，序列类型（0:不考虑降雨,1:倾向值,2:上限值,3:下限值），支持同时多个，是否只看出口断面
        //返回格式：map集合，主键是统计属性，值是对应的数据

        String userName = params.getString("userName");

        String ly = params.getString("ly");

        JSONArray arr = params.getJSONArray("typeList");

        if (null == arr) {
            arr = JSONArray.parseArray("[0]");
        }
        boolean isFlowOrReg = null == params.getBoolean("isFlowOrReg") ? true : params.getBoolean("isFlowOrReg");
        if (null == arr) {
            arr = JSONArray.parseArray("[0]");
        }

        List<Integer> type = JSONArray.parseArray(arr.toJSONString(), Integer.class);

        boolean onlyOutSec = params.getBoolean("onlyOutSec");

        List<Map<String, String>> list = hfWebService.getAllSecForeStaticMap(userName, ly, type, onlyOutSec, isFlowOrReg);

        //表头数据
        List<JSONObject> tableHeader = new LinkedList<>();

        for (int i = 0; i < list.size(); i++) {

            Map<String, String> map = list.get(i);

            for (String str : map.keySet()) {

                JSONObject jsonObject = new JSONObject();

                jsonObject.put("prop", str);
                jsonObject.put("label", str);

                tableHeader.add(jsonObject);
            }
            break;
        }


        return new Message().ok(666, "success").addData("tableHeader", tableHeader).addData("tableData", list);
    }


    public static Message doDeleteResultList(JSONObject params) {


        Map<String, Object> map = JSONObject.parseObject(params.toJSONString(), Map.class);

        boolean flag = HFWebService.doDeleteResultList(map);

        if (!flag) {
            return new Message().error(333, "error");
        }

        return new Message().ok(666, "success");
    }

    public static Message doDeleteSingleResult(JSONObject params) {

        Map<String, String> map = JSONObject.parseObject(params.toJSONString(), Map.class);

        boolean flag = HFWebService.doDeleteSingleResult(map);
        if (!flag) {
            return new Message().error(333, "error");
        }

        return new Message().ok(666, "success");
    }


    public static Message floodGetDataByTime(JSONObject params) throws Exception {


        String bTime = params.getString("bTime");

        String eTime = params.getString("eTime");

        Long adid = params.getLong("adid");

        List<Object> objectList = new ArrayList<>();

        String sql = "select ADID,YBT, YBDT,YBNUM,TIMETYPE, TIMESPAN, BFP,BADJ,HFFL, FXT, HL_1, HL_3, HL_5, HL_7, S1, S2, BREC,FPAREA,YBR,BPUB, SCHNAME, FOREOBJNAME, SECNAME, MODELNAME, RESTYPE, FORECASTTYPE from HFIDX where 1=1    ";

        if (StringUtils.isNotBlank(bTime)) {

            sql += " and ybt >= ? ";

            objectList.add(DateUtil.calendar(DateUtil.parseDateTime(bTime)));
        }

        if (StringUtils.isNotBlank(eTime)) {
            sql += " and ybt <= ? ";

            objectList.add(DateUtil.calendar(DateUtil.parseDateTime(eTime)));
        }

        if (null != adid) {

            sql += " and adid= ? ";

            objectList.add(adid);
        }

        // executeSql(String sql, Class<T> classFlag, Object[] param, String serviceFlag)
        List<HFIdx> list = DBManager.executeSql(sql, HFIdx.class, objectList.toArray(), "wds");


        List<JSONObject> data = new ArrayList<>();
        //转化
        for (HFIdx hfIdx : list) {

            JSONObject js = JSONObject.parseObject(JSON.toJSONString(hfIdx));

            String ybt = TimeUtil.CalendarToString(hfIdx.getYbt(), DateFormatter.SECOND_FORMATTER);

            String ybdt = TimeUtil.CalendarToString(hfIdx.getYbdt(), DateFormatter.SECOND_FORMATTER);

            js.put("ybt", ybt);

            js.put("ybdt", ybdt);

            data.add(js);
        }


        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", data);
    }


    public static Message floodSelectByOne(JSONObject params) {

        Long adid = params.getLong("adid");

        String ybt = params.getString("ybt");

        String ybdt = params.getString("ybdt");


        String sql = "SELECT ADID ,T,DT,D,S,FP,YBDT FROM ADXLD where 1=1 ";

        List<Object> objectList = new ArrayList<>();

        if (null != adid) {

            sql += " and adid=?";
            objectList.add(adid);
        }

        if (StringUtils.isNotBlank(ybt)) {

            sql += " and t=? ";

            objectList.add(DateUtil.calendar(DateUtil.parseDateTime(ybt)));
        }

        if (StringUtils.isNotBlank(ybdt)) {
            sql += "and ybdt=? ";

            objectList.add(DateUtil.calendar(DateUtil.parseDateTime(ybdt)));
        }

        sql += " order by dt  ";

        List<ADXLD> list = DBManager.executeSql(sql, ADXLD.class, objectList.toArray(), "wds");

        List<JSONObject> data = new ArrayList<>();

        for (ADXLD adxld : list) {

            JSONObject js = JSONObject.parseObject(JSON.toJSONString(adxld));

            String dt = TimeUtil.CalendarToString(adxld.getDt(), DateFormatter.SECOND_FORMATTER);

            js.put("dt", dt);

            String t = TimeUtil.CalendarToString(adxld.getT(), DateFormatter.SECOND_FORMATTER);

            js.put("t", t);

            String ybdtTime = TimeUtil.CalendarToString(adxld.getYbdt(), DateFormatter.SECOND_FORMATTER);

            js.put("ybdt", ybdtTime);

            data.add(js);

        }


        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", data);


    }


    public static Message selectAllDataTypeById(JSONObject params) {


        String bTime = params.getString("bTime");

        String eTime = params.getString("eTime");

        Long adid = params.getLong("adid");

        //返回值
        List<Map<String, List<JSONObject>>> answer = new ArrayList<>();

        String sql = "select * from ADXLD where adid=" + adid + " and dt>=to_date('" + bTime + "','YYYY-MM-DD HH24:MI:SS') and dt<=to_date('" + eTime + "','YYYY-MM-DD HH24:MI:SS')  order by dt  ";

        List<ADXLD> list = DBManager.executeSql(sql, ADXLD.class, new Object[]{}, "wds");

        if (CollUtil.isEmpty(list)) return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", answer);

        List<JSONObject> data = new ArrayList<>();

        for (ADXLD adxld : list) {

            JSONObject js = JSONObject.parseObject(JSON.toJSONString(adxld));

            String dt = TimeUtil.CalendarToString(adxld.getDt(), DateFormatter.SECOND_FORMATTER);

            js.put("dt", dt);

            String t = TimeUtil.CalendarToString(adxld.getT(), DateFormatter.SECOND_FORMATTER);

            js.put("t", t);

            data.add(js);

        }

        //获取开始时间、结束时间的小时个数
        long num = (DateUtil.between(DateUtil.parseDateTime(bTime), DateUtil.parseDateTime(eTime), DateUnit.HOUR) + 1);

        Map<String, List<JSONObject>> map = data.stream().collect(Collectors.groupingBy(x -> x.getString("t")));

        Map<String, List<JSONObject>> resultMap = new HashMap<>();

        for (String str : map.keySet()) {

            List<JSONObject> strList = map.get(str);

            if (strList.size() == num) {
                resultMap.put(str, strList);
            }
        }

        if (MapUtil.isNotEmpty(resultMap)) {

            List<String> stringList = new ArrayList<>(resultMap.keySet());

            String sqlHfinx = "select ADID,YBT, YBDT,YBNUM,TIMETYPE, TIMESPAN, BFP,BADJ,HFFL, FXT, HL_1, HL_3, HL_5, HL_7, S1, S2, BREC,FPAREA,YBR,BPUB, SCHNAME, FOREOBJNAME, SECNAME, MODELNAME, RESTYPE, FORECASTTYPE from HFIDX where   (";

            for (int i = 0; i < stringList.size(); i++) {

                String st = stringList.get(i);

                if (i == 0) {
                    sqlHfinx += " ybt=to_date('" + st + "','YYYY-MM-DD HH24:MI:SS') ";
                } else {
                    sqlHfinx += " or ybt=to_date('" + st + "','YYYY-MM-DD HH24:MI:SS') ";
                }


            }

            sqlHfinx += " ) and ADID =" + adid + "";

            List<HFIdx> listHfindx = DBManager.executeSql(sqlHfinx, HFIdx.class, new Object[]{}, "wds");

            //转化
            for (HFIdx hfIdx : listHfindx) {

                String ybt = TimeUtil.CalendarToString(hfIdx.getYbt(), DateFormatter.SECOND_FORMATTER);

                String schname = hfIdx.getSchname();

                Map<String, List<JSONObject>> m = new HashMap<>();

                List<JSONObject> v = resultMap.get(ybt);

                m.put(schname, v);

                answer.add(m);

            }
        }
        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", answer);

    }


    public static Message modelComputation(JSONObject params) {

        String userName = params.getString("userName");

        List<Map<String, Object>> allForecastListMap = hfWebService.getAllForecastListMap(userName);

        for (int i = 0; i < allForecastListMap.size(); i++) {

            Map<String, Object> map = allForecastListMap.get(i);

            Map<String, Double> value = new LinkedHashMap<>();

            Map<Calendar, Double> valMap = (Map) map.get("dataList");

            for (Calendar calendar : valMap.keySet()) {

                String time = DateUtil.formatDateTime(DateUtil.date(calendar));

                Double v = valMap.get(calendar);

                value.put(time, v);

            }

            map.put("dataList", value);
        }

        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", allForecastListMap);
    }

    public static synchronized Message aSetOfProcesses(JSONObject params) {

        String userName = params.getString("userName");
        String schemeName = params.getString("schemeName");
        String forecastTime = params.getString("forecastTime");

        if (userName == null || userName.trim().isEmpty()) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "userName不能为空");
        }

        if (schemeName == null || schemeName.trim().isEmpty()) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "schemeName不能为空");
        }

        if (forecastTime == null || forecastTime.trim().isEmpty()) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST, "forecastTime不能为空");
        }

        // 严格校验完整时间，禁止无效日期被自动调整或缺失时间时退回当前时间。
        if (!forecastTime.matches("[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}")) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST,
                    "forecastTime格式错误，应为yyyy-MM-dd HH:mm:ss且为有效日期时间");
        }
        Calendar calendar = Calendar.getInstance();
        SimpleDateFormat formatter = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        formatter.setLenient(false);
        try {
            calendar.setTime(formatter.parse(forecastTime));
        } catch (ParseException e) {
            return new Message().error(HttpStatus.HTTP_BAD_REQUEST,
                    "forecastTime格式错误，应为yyyy-MM-dd HH:mm:ss且为有效日期时间");
        }

        // 默认进行预报计算、存库，预报时间由调用方指定，按服务器默认时区解析。
        hfWebService.initialize(userName, hWindow, hfScheme);
        return DefaultForecastResponse.run(hfWebService, hWindow, hfScheme,
                userName, schemeName, calendar, defaulttype);
    }

    public static Message selectDataForCalculation(JSONObject params) {

        //预报数据
        Map<String, Map<String, Map<Calendar, String>>> forecastListMap = new HashMap<>();

        String userName = params.getString("userName");

        List<JSONObject> list = JSONObject.parseArray(JSON.toJSONString(params.getJSONArray("data")), JSONObject.class);

        Map<Calendar, String> observedFlow = new TreeMap<>();
        list.forEach(x -> {

            Set<String> set = x.keySet();

            Calendar time = TimeUtil.strToCalendarByFormat(x.getString(TIME_STYLE), 99);

            observedFlow.put(time, x.getString("实测流量"));

            set.forEach(k -> {
                if (!k.equals(TIME_STYLE) && k.indexOf("-") != -1) {
                    List<String> t = Arrays.asList(k.split("-"));

                    //模型方案名
                    String modelSchName = t.get(2);

                    //预报序列名
                    String dpVecName = t.get(t.size() - 1);

                    String value = x.getString(k);

                    Map<Calendar, String> v = new HashMap<>();

                    v.put(time, value);

                    Map<String, Map<Calendar, String>> secondMap = forecastListMap.get(modelSchName);


                    if (null == secondMap) {
                        secondMap = new HashMap<>();

                        secondMap.put(dpVecName, v);

                        forecastListMap.put(modelSchName, secondMap);

                    } else {
                        Map<Calendar, String> v1 = secondMap.get(dpVecName);

                        if (null == v1) {

                            secondMap.put(dpVecName, v);
                        } else {
                            v1.putAll(v);
                        }

                    }


                }
            });

        });


        // 按时间排序，使并列峰值与新增雨峰统计统一取最早时刻。
        forecastListMap.values().forEach(series -> series.replaceAll((key, values) -> new TreeMap<>(values)));
        List<String> dragStaticInfo = hfWebService.getDragStaticInfo(userName, forecastListMap);
        HFRunConSet brushRun = hfWebService.getRunconset(userName);
        boolean brushSimulation = brushRun != null
                && brushRun.getRunMode() == HFRunConSet.HFRunMode.HisTimeSimulation;
        dragStaticInfo = BrushRainfallStatistics.append(dragStaticInfo, forecastListMap, brushSimulation, observedFlow);


        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", dragStaticInfo);
    }


    public static Message carryingCapacity(JSONObject params) {

        //50.进行承洪能力分析
        //对应方法：Map<String, Map<String, String>> doFloodWithstandAnalysis(String userName, String foreObjName,String secName, double limitWaterLevel)
        //传入参数：用户名，预报对象名，断面名，目标水位
        //返回格式：外层map的主键是模型，中间层map的主键是要素名，值是结果
        String userName = params.getString("userName");
        //预报对象名
        String foreObjName = params.getString("ybdx");
        //断面名
        String secName = params.getString("dm");
        //目标水位
        double limitWaterLevel = params.getDouble("limitWaterLevel");
        List<String> list = hfWebService.doFloodWithstandAnalysis(userName, foreObjName, secName, limitWaterLevel);
        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", list);
    }

//    public static void saveAbnormalWeather(JSONObject params) {
//        //        岷江-紫坪铺154400、嘉陵江-亭子口154705、大渡河-瀑布沟154210、雅砻江-二滩154100
//        // 入库点号 15400090
//        String[] sectionNames = "紫坪铺,亭子口,瀑布沟,二滩".split(",");
//        String[] senids = "154400,154705,154210,154100".split(",");
//        String[] foreObjNames = "四川预报电站,四川预报电站,四川预报电站,四川预报电站".split(",");
//        String type = "1,2,3";
//        String timeType = params.getString("falx");
//        List<Integer> typeList = Arrays.asList(type.split(",")).stream().map(x -> Integer.parseInt(x)).collect(Collectors.toList());
//        String userName = params.getString("userName");
//        String basinName = "长江上游流域";
//        Map<Long, JSONObject> datas = new HashMap<>();
//        for (int i = 0; i < sectionNames.length; i++) {
//            List<Map<String, Object>> hisList = hfWebService.getSecObservedListMap(userName, basinName, foreObjNames[0], sectionNames[i]);
//            if (hisList != null && hisList.size() > 0) {
//                HashMap<Calendar, String> hisDatas = JSONObject.parseObject(JSON.toJSONString(hisList.get(0).get("data")), new TypeReference<HashMap<Calendar, String>>() {
//                });
//                for (Map.Entry<Calendar, String> entry : hisDatas.entrySet()) {
//                    JSONObject data = new JSONObject();
//                    data.put("time", entry.getKey().getTimeInMillis());
//                    if (datas.containsKey(entry.getKey().getTimeInMillis())) {
//                        data = datas.get(entry.getKey().getTimeInMillis());
//                    } else {
//                        datas.put(entry.getKey().getTimeInMillis(), data);
//                    }
//                    data.put("real", (data.containsKey("real") ? data.getDouble("real") : 0) + (entry.getValue().equals("") ? 0 : Double.parseDouble(entry.getValue())));
//                    Double avgFlow = getAvgFlow(senids[i], timeType, entry.getKey(), 5);
//                    if (avgFlow != null)
//                        data.put("avg", (data.containsKey("avg") ? data.getDouble("avg") : 0) + avgFlow.doubleValue());
//                }
//            }
//            Map<String, Map<String, Map<String, Object>>> secForecastMap = hfWebService.getSecForecastListMap(userName, basinName, foreObjNames[i], sectionNames[i], false, typeList);
//
//            Set<String> keyset = secForecastMap.keySet();
//            if (secForecastMap.get(keyset.iterator().next()).size() <= 0) {
//                System.out.println(basinName + foreObjNames[i] + sectionNames[i] + "没预报");
//            } else {
//                LinkedHashMap<Long, String> foreData = JSONObject.parseObject(JSON.toJSONString(secForecastMap.get(keyset.iterator().next()).get("m_FPAvgRCQCal").get("data")), new TypeReference<LinkedHashMap<Long, String>>() {
//                });
//                for (Map.Entry<Long, String> entry : foreData.entrySet()) {
//                    JSONObject data = new JSONObject();
//                    data.put("time", entry.getKey());
//                    if (datas.containsKey(entry.getKey())) {
//                        data = datas.get(entry.getKey());
//                    } else {
//                        datas.put(entry.getKey(), data);
//                    }
//                    data.put("fore", (data.containsKey("fore") ? data.getDouble("fore") : 0) + (entry.getValue().equals("") ? 0 : Double.parseDouble(entry.getValue())));
//                    if (!data.containsKey("real")) {
//                        Double avgFlow = getAvgFlow(senids[i], timeType, DBOpUtil.getCalendar(entry.getKey()), 5);
//                        if (avgFlow != null)
//                            data.put("avg", (data.containsKey("avg") ? data.getDouble("avg") : 0) + avgFlow.doubleValue());
//                    }
//                }
//            }
//        }
//
//        List<JSONObject> list = new ArrayList<>();
//        list = datas.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(Map.Entry::getValue).collect(Collectors.toList());
//
//        for (int i = 0; i < list.size(); i++) {
//            JSONObject data = list.get(i);
//            int flag = 0;
//            double flow = data.getDouble("fore");
//            //有实测值用实测值
//            if (data.containsKey("real")) {
//                flow = data.getDouble("real");
//            }
//            double deviation = 0d;
//            if (data.containsKey("avg")) {
//
//                double avg = data.getDouble("avg");
//                if (avg != 0) {
//                    deviation = (flow - avg) / avg;
//                }
//
//            }
//            if (deviation > 0.2) {
//                flag = 1;
//            } else if (deviation < -0.2) {
//                flag = -1;
//            } else {
//                //滑动偏差
//                if (i >= 2) {
//                    double sum = 0;
//                    for (int j = 1; j <= (i > 2 ? 3 : 2); j++) {
//                        if (list.get(i - j).containsKey("real"))
//                            sum += list.get(i - j).getDouble("real");
//                        else
//                            sum += list.get(i - j).getDouble("fore");
//                    }
//                    if (sum != 0) {
//                        if ((sum / (i > 2 ? 3 : 2) - flow) / (sum / (i > 2 ? 3 : 2)) > 0.15)
//                            flag = 1;
//                    }
//
//                }
//            }
//            String tableName = "hourdb";
//            if (timeType.equals("日")) tableName = "daydb";
//
//
//            String sql = "insert into " + tableName + "(senid,time,v,avgv) values (15400090," + TimeFunc.toDbString(data.getLongValue("time")) + "," + flag + "," + flag + ")";
//            try {
//                //System.out.println(sql);
//                DBOpUtil.exeHisDBExeWeb(sql);
//            } catch (Exception ei) {
//                //如果实测值或预测值时间大于当前,覆盖
//                if (data.containsKey("real") || data.getLong("time") > Calendar.getInstance().getTimeInMillis()) {
//                    sql = "update " + tableName + " set v = " + flag + ",avgv = " + flag + " where senid = 15400090 and time = " + TimeFunc.toDbString(data.getLongValue("time"));
//                    try {
//                        DBOpUtil.exeHisDBExeWeb(sql);
//                    } catch (Exception eu) {
//                        eu.printStackTrace();
//                    }
//                }
//            }
//
//
//        }
//
//    }

    public static JSONObject getBasinFlow(JSONObject params) {
//        岷江-紫坪铺154400、嘉陵江-亭子口154705、大渡河-瀑布沟154210、雅砻江-二滩154100
        String sectionName = params.getString("sectionNames");
        String basinName = params.getString("basinNames");
        String foreObjName = params.getString("foreObjNames");

        sectionName = WATERSHEDSTATISTICS_DM;
        basinName = WATERSHEDSTATISTICS_BASINNAME;
        foreObjName = WATERSHEDSTATISTICS_FOREOBJNAME;

        JSONObject return_data = new JSONObject();
        String userName = params.getString("userName");
        double[] weights = WATERSHEDSTATISTICS_WEIGHTS;
        String[] sectionNames = sectionName.split(",");
        String[] foreObjNames = foreObjName.split(",");
        String type = params.getString("type");
        String timeType = params.getString("falx");
        if (StringUtils.isBlank(type)) {
            type = SequenceType.SEQUENCE_TYPE1.getIndex() + "";  //默认不考虑降雨
        }
        List<Integer> typeList = Arrays.asList(type.split(",")).stream().map(x -> Integer.parseInt(x)).collect(Collectors.toList());
        JSONArray pieData = new JSONArray();
        JSONArray processData = new JSONArray();
//        JSONArray basinData = JSONArray.parseArray("[\"大渡河\",\"雅砻江\",\"岷江\",\"嘉陵江\",\"全网\"]");
        List<String> basinData = new ArrayList<>(Arrays.asList(WATERSHEDSTATISTICS_RIVER.split(",")));
        basinData.add("全网");
        JSONArray compareData = new JSONArray();

        double basinFlow = 0d;
        double basinForeFlow = 0d;
        return_data.put("pieData", pieData);
        return_data.put("processData", processData);
        return_data.put("basinData", basinData);
        return_data.put("compareData", compareData);
        for (int i = 0; i < sectionNames.length; i++) {
            boolean flag = false;
            //if (sectionNames[i].equals("瀑布沟")) flag = true;
            Map<String, Map<String, Map<String, Object>>> secForecastMap = hfWebService.getSecForecastListMap(userName, basinName, foreObjNames[0], sectionNames[i], flag, typeList);

            Set<String> keyset = secForecastMap.keySet();
            if (MapUtil.isEmpty(secForecastMap) || secForecastMap.get(keyset.iterator().next()).size() <= 0) {
                System.out.println(basinName + foreObjNames[0] + sectionNames[i] + "没预报");
                continue;
            }
            LinkedHashMap<Long, String> datas = JSONObject.parseObject(JSON.toJSONString(secForecastMap.get(keyset.iterator().next()).get("m_FPAvgRCQCal").get("data")), new TypeReference<LinkedHashMap<Long, String>>() {
            });
            double foreFlow = 0;
            JSONObject process = new JSONObject();
            process.put("name", basinData.get(i));
            process.put("type", "line");
            JSONArray data = new JSONArray();
            process.put("data", data);
            for (Map.Entry<Long, String> entry : datas.entrySet()) {
                data.add(JSONArray.parseArray("[\"" + TimeFunc.getFormatStr(DBOpUtil.getCalendar(entry.getKey()), "yyyy-MM-dd HH:mm:ss") + "\",\"" + entry.getValue() + "\"]"));
                foreFlow += Double.parseDouble(entry.getValue());
            }
            processData.add(process);
            pieData.add(JSONObject.parseObject("{name:\"" + basinData.get(i) + "\",value:" + foreFlow / data.size() + "}"));

            try {
                Calendar btime = DBOpUtil.getCalendar(TimeFunc.parseDateTime(data.getJSONArray(0).getString(0)));
                Calendar etime = DBOpUtil.getCalendar(TimeFunc.parseDateTime(data.getJSONArray(data.size() - 1).getString(0)));
                Double flow = getAvgFlow(flowSenids.getString(sectionNames[i]), timeType, TimeFunc.add(btime, 0, -1), TimeFunc.add(etime, 0, -1));
                Double value = null;
                if (flow != null) {
                    basinFlow += flow * weights[i];
                    basinForeFlow += foreFlow / data.size() * weights[i];
                    if (flow != 0) {
                        value = ((foreFlow / data.size() - flow) / flow * 100);
                    }
                }
                compareData.add(value);
            } catch (ParseException e) {
                e.printStackTrace();
            }
        }
        if (basinFlow != 0) {
            compareData.add((basinForeFlow - basinFlow) / basinFlow * 100);
        }

        //装机占比
        File file = new File("conf/forecast/pieData.json");
        if (FileUtil.exist(file)) {
            cn.hutool.json.JSONArray array = JSONUtil.readJSONArray(file, Charset.forName("UTF-8"));
            return_data.put("pieData", array);

        }

        //排序
        if (CollUtil.isNotEmpty(basinData)) {
            String element = basinData.remove(basinData.size() - 1);
            basinData.add(0, element);
            Collections.reverse(basinData);
        }
        if (CollUtil.isNotEmpty(compareData)) {
            Object ele = compareData.remove(compareData.size() - 1);
            compareData.add(0, ele);
            Collections.reverse(compareData);
        }


        return return_data;
    }

    //获取指定时间范围均值
    private static Double getAvgFlow(String senid, String type, Calendar btime, Calendar etime) {
        Double flow = null;
        btime = TimeFunc.add(btime, type.equals("日") ? 5 : 6, 1);
        etime = TimeFunc.add(etime, type.equals("日") ? 5 : 6, 1);
        String table = "hourdb";
        switch (type) {
            case "日":
                table = "daydb";
        }
        if (StrUtil.equals("WOU", SqlManager.getServiceNames()[0])) {
            table = "WOU_DATA_HOURDB";
            switch (type) {
                case "日":
                    table = "WOU_DATA_DAYDB";
            }
        }
        String sql = "select avg(v) from " + table + " where senid = " + senid + " and time >= " + TimeFunc.toDbString(btime) + " and time <= " + TimeFunc.toDbString(etime);

        List<Double> list = DBManager.executeSql(sql, Double.class, new ArrayList[0], SqlManager.getServiceNames()[0]);
        if (list.size() > 0) flow = list.get(0);
//
//        try {
//            ResultSetInterface rs = DBOpUtil.exeHisDBSelSqlWeb(sql);
//            if (rs.getRowNum() > 0) flow = rs.getDouble(0, 0);
//        } catch (Exception e) {
//        }
        return flow;
    }


    public static void main(String[] args) {

        SimpleDateFormat sDateFormat = new SimpleDateFormat("yyyy-MM-dd HH");
        String winFilePath = FilePathConstant.HFWINDOW_XML_FILEPATH;
        String schemeFilePath = FilePathConstant.HFSCHEME_XML_FILEPATH;
        File winFile = new File(winFilePath);
        if (!winFile.exists()) {
            winFile = new File("HFWindowConf.xml");
        }

        SAXReader saxReader = new SAXReader();
        saxReader.setEncoding("UTF-8");
        File file = new File(schemeFilePath);
        if (!file.exists()) {
            file = new File("HFSchemeConf.xml");
        }
        String userName = "gyf";
        HFWebService service = new HFWebService("zh", winFile, file);
        service.initialize(userName, winFile, file);

        List<String> list = service.getAllFutureRainSource(userName);


        List<String> allSchemeNameList = service.getAllSchemeNameList();
        String schemeName = allSchemeNameList.get(0);
        List<String> allBasinNameList = service.getAllBasinNameList(schemeName);
        String basinName = allBasinNameList.get(0);
        List<String> foreObjNameList = service.getAllForeObjNameList(schemeName,
                allBasinNameList.get(0));
        List<String> allForeModelList = service.getAllForeModelList();
        String foreMode = allForeModelList.get(0);

        //24.获取选中的预报降雨源
        //对应方法：String getSelectedRainSourceName(String userName)
        //传入参数：用户名
        //返回格式：选中的预报降雨源名称
        String rainSourceName = service.getSelectedRainSourceName(userName);

        Calendar foreBTime = Calendar.getInstance();
        Date parse;
        try {
            parse = sDateFormat.parse("2026-04-02 14");
            foreBTime.setTime(parse);
        } catch (ParseException e1) {
            // TODO Auto-generated catch block
            e1.printStackTrace();
        }

        service.initReadConditions(userName, schemeName, foreMode, foreBTime, basinName, foreObjNameList);

        Map<String, Object> readData = new HashMap<>();
        try {
            readData = service.readData(userName);
        } catch (Exception e2) {
            // TODO: handle exception
        }

        //页面功能：获取某个流域下所有断面历史流量的最大最小值
        Map<String, Map<String, String>> map = service.getSecHisCharaMap(userName, basinName);

        Map<String, Map<String, Object>> resultMap = new HashMap<>();

        //24.获取指定预报对象集合下的所有水库断面集合
        //对应方法：Map<HFSection, String> getAllReservoirSecMap(String userName, String schemeTypeStr, String basinName,List<String> foreObjNameList)
        //传入参数：用户名，方案类型名，流域名，预报对象名称集合
        //返回格式：主键是断面对象，值是对应的预报对象名

        Map<HFSection, String> mapSk = service.getAllReservoirSecMap(userName, foreMode, basinName, foreObjNameList);
        //获取所有方案
        Map<String, String> fanMap = service.getAllModelNameList(userName);

        List<Map<String, String>> sectionList = service.getAllSectionLatestInfo(userName);

        List<Map<String, Object>> basinRainDataList = service.getBasinRainDataList(userName, "一般来水预报方案",
                1, false, false);
        StringBuffer stringBuffer = new StringBuffer();
        for (Map<String, Object> map2 : basinRainDataList) {
            Calendar time = (Calendar) map2.get("time");
            String value = (String) map2.get("倾向值");
            stringBuffer.append(sDateFormat.format(time.getTime()));
            stringBuffer.append("   ");
            stringBuffer.append(value);
            stringBuffer.append("\n");

        }
        System.out.println(stringBuffer.toString());
    }


    public static Message precisionEvaluation(JSONObject params) {

        String type = params.getString("type");

        String startTime = params.getString("startTime");
        String endTime = params.getString("endTime");
        String stationName = params.getString("stationName");

        //根据时间类型、电站名称组装实测、预测点号500
        BiMap<String, String> map = getFlowSenids(type, stationName);

        Set<String> keySet = map.keySet();
        Long[] senidArr = keySet.stream().map(x -> Long.parseLong(x)).toArray(Long[]::new);

        String mark = "hf_read_hourdb_v_byEvaluate";
        String markShi = "hf_read_hourdb_v";
        DateField dateField = DateField.HOUR_OF_DAY;
        if (StrUtil.equals("日", type)) {
            mark = "hf_read_daydb_v_byEvaluate";
            markShi = "hf_read_daydb_v";
            dateField = DateField.DAY_OF_YEAR;
        }

        Calendar BegT = DateUtil.calendar(DateUtil.offset(DateUtil.parseDateTime(startTime), dateField, 1));
        Calendar EndT = DateUtil.calendar(DateUtil.offset(DateUtil.parseDateTime(endTime), dateField, 1));

        List<HPSTimeDoubleValue> list = new ArrayList<>();

//        List<HFDataPoint> list = HFDatabaseDoc.readHisSenDBFromSLSDByCommon(senidArr, BegT, EndT, timeType, false, 1);
        Object[] param = new Object[]{new Long[]{Long.parseLong(map.getKey("prediction"))}, BegT, EndT};
        List<HPSTimeDoubleValue> list1 = DBManager.getTable(mark, HPSTimeDoubleValue.class, param);
        if (CollUtil.isNotEmpty(list1)) {
            list.addAll(list1);
        }

        Object[] param1 = new Object[]{new Long[]{Long.parseLong(map.getKey("flow"))}, BegT, EndT};
        List<HPSTimeDoubleValue> list2 = DBManager.getTable(markShi, HPSTimeDoubleValue.class, param1);
        if (CollUtil.isNotEmpty(list2)) {
            list.addAll(list2);
        }

        Map<String, JSONObject> objectMap = new HashMap<>();

        for (HPSTimeDoubleValue hpsTimeDoubleValue : list) {
            String time = DateUtil.formatDateTime(DateUtil.offset(DateUtil.date(hpsTimeDoubleValue.getTime()), dateField, -1));
            String prop = map.get(hpsTimeDoubleValue.getId() + "");
            JSONObject json = new JSONObject();
            json.put(TIME_STYLE, time);
            json.put(prop, hpsTimeDoubleValue.getValue());

            if (null == objectMap.get(time)) {
                objectMap.put(time, json);
            } else {
                JSONObject js = objectMap.get(time);
                js.putAll(json);
                objectMap.put(time, js);
            }

        }
        List<JSONObject> value = new ArrayList<>();
        if (MapUtil.isNotEmpty(objectMap)) {
            value = objectMap.values().stream().sorted(Comparator.comparing(x -> x.getString(TIME_STYLE))).collect(Collectors.toList());
        }

        return new Message().
                ok(HttpStatus.HTTP_OK, "success").addData("content", value);
    }

    //根据时间类型、电站名称组装实测、预测点号
    private static BiMap<String, String> getFlowSenids(String type, String stationName) {

        Document document = XmlUtil.readXML(hfScheme);

        String xmlStr = XmlUtil.toStr(document);

        cn.hutool.json.JSONObject json = JSONUtil.parseFromXml(xmlStr);

        cn.hutool.json.JSONObject foreSchemeSet = json.getJSONObject("foreSchemeSet");

        Object obj = foreSchemeSet.get("scheme");
        cn.hutool.json.JSONArray ARR = new cn.hutool.json.JSONArray();
        if (obj instanceof cn.hutool.json.JSONArray) {
            ARR = json.getJSONObject("foreSchemeSet").getJSONArray("scheme");
        } else {
            cn.hutool.json.JSONObject setJSONObject = foreSchemeSet.getJSONObject("scheme");
            ARR.add(setJSONObject);
        }

        BiMap<String, String> map = new BiMap<>(new HashMap<>());

        DecimalFormat decimalFormat = new DecimalFormat("00");
        String timeType = "RSHour";
        String timeNum = "02";
        if (StrUtil.equals("日", type)) {
            timeType = "RSDay";
            timeNum = "03";
        }

        //获取04固定死
        int indexNum = ArrayUtil.indexOf(EnumConstant.HFForeResType.foreResTypeElement, "m_FPAvgRCQCal");
        int num = EnumConstant.HFForeResType.foreResTypeVal[indexNum];
        String suffixNum = decimalFormat.format(num);

        List<JSONObject> stationList = JSONArray.parseArray(ARR.toString(), JSONObject.class);

        for (JSONObject station : stationList) {

            if (StrUtil.equals(timeType, station.getString("timeType"))) {

                JSONObject modelScheme = station.getJSONObject("basin")
                        .getJSONObject("watershed")
                        .getJSONObject("course")
                        .getJSONObject("foreObj")
                        .getJSONObject("modelScheme");
                //步长 如果是个位数前面补0
                String foreTimeStep = decimalFormat.format(modelScheme.getInteger("foreTimeStep"));
                String modelSchID = decimalFormat.format(modelScheme.getInteger("modelSchID"));

                JSONArray interSection = station.getJSONObject("basin")
                        .getJSONObject("watershed")
                        .getJSONObject("course")
                        .getJSONObject("foreObj")
                        .getJSONObject("modelScheme")
                        .getJSONObject("outSection")
                        .getJSONArray("interSection");

                JSONObject section = getChildren(interSection.toJavaList(JSONObject.class), stationName);

                //判断是否有预测点号。如果没有就拼接
                String actualId = null;
                if (null != section.get("publishIdConfig")) {
                    JSONObject publishIdConfig = section.getJSONObject("publishIdConfig");
                    if (null != publishIdConfig) {
                        Object dataSet = publishIdConfig.get("dataSet");
                        if (null != dataSet) {
                            if (dataSet instanceof JSONArray) {
                                for (int i = 0; i < publishIdConfig.getJSONArray("dataSet").size(); i++) {
                                    JSONObject jsonObject = publishIdConfig.getJSONArray("dataSet").getJSONObject(i);
                                    if (StrUtil.equals(jsonObject.getString("dataSetName"), "m_FPAvgRCQCal")) {
                                        actualId = jsonObject.getString("publishId");
                                        break;
                                    }
                                }
                            } else {
                                if (StrUtil.equals(publishIdConfig.getJSONObject("dataSet").getString("dataSetName"), "m_FPAvgRCQCal")) {
                                    actualId = publishIdConfig.getJSONObject("dataSet").getString("publishId");
                                }
                            }

                        }
                    }

                }

                if (StrUtil.isBlank(actualId)) {
                    //获取测站点号
                    String stationId = section.getString("interSecId");
                    //拼接预测点号
                    actualId = stationId + timeNum + foreTimeStep + modelSchID + suffixNum;
                }

                //获取实测点号
                String flowId = section.getJSONObject("HFDataSourceVec").getJSONObject("HFDataSource").getString("flowid");
                map.put(flowId, "flow");
                map.put(actualId, "prediction");
                return map;

            }
        }

        return map;
    }


    private static JSONObject getChildren(List<JSONObject> interSection, String interSecName) {
        for (JSONObject section : interSection) {
            if (StrUtil.equals(interSecName, section.getString("interSecName"))) {
                return section;
            }

            Object subSectionObj = section.get("interSection");
            if (subSectionObj == null) {
                continue;
            }

            List<JSONObject> subSections = new ArrayList<>();

            if (subSectionObj instanceof JSONArray) {
                subSections = ((JSONArray) subSectionObj).toJavaList(JSONObject.class);
            } else if (subSectionObj instanceof JSONObject) {
                subSections.add((JSONObject) subSectionObj);
            }

            JSONObject result = getChildren(subSections, interSecName);
            if (result != null) {
                return result;
            }
        }

        return null;
    }


    private static List<JSONObject> getDataByCalendar(Map<Calendar, String> map) {

        List<JSONObject> list = new ArrayList<>();

        for (Calendar calendar : map.keySet()) {

            String time = DateUtil.formatDateTime(DateUtil.date(calendar));

            String value = map.get(calendar);

            JSONObject jsonObject = new JSONObject();
            jsonObject.put(TIME_STYLE, time);
            jsonObject.put("value", value);
            list.add(jsonObject);

        }


        return list;
    }

    public static Message deductionInit(JSONObject params) {

        String userName = params.getString("userName");
        //获取开始时间
        String time = params.getString("time");
        //方案类型
        String falx = params.getString("falx");

        hfWebService.initialize(userName, hWindow, hfScheme);

        //获取所有的预报模式
        Map<String, Object> data = defaultData(params).getData();
        Map<String, Object> valueData = (Map<String, Object>) data.get("data");
        params.put("ybms", HFRunConSet.HFRunMode.getDesp(HFRunConSet.HFRunMode.RealTimeForecast));

        //流域名称
        Map<String, List<String>> lyMap = (Map<String, List<String>>) valueData.get("lyMap");
        List<String> lyList = lyMap.get(falx);
        params.put("ly", lyList.get(0));

        //预报对象
        Map<String, List<String>> ybObList = (Map<String, List<String>>) valueData.get("ybObList");
        List<String> ybObL = ybObList.get(lyList.get(0));
        JSONArray array = new JSONArray();
        array.addAll(ybObL);
        params.put("ybdx", array);

        hfWebService.initReadConditions(userName, params.getString("falx"), params.getString("ybms"), TimeUtil.strToCalendarByFormat(time, 99), params.getString("ly"), ybObL);

        hfWebService.readData(userName);

        return new Message().ok(HttpStatus.HTTP_OK, "success");
    }

    public static Message catchmentRainfall(JSONObject params) {

        Map<String, List<JSONObject>> result = new HashMap<>();
        String userName = params.getString("userName");
        //流域名称
        String basinName = params.getString("basinName");
        //获取配置文件rainfallForecast.json
        File file = new File(System.getProperty("user.dir") + "/conf/forecast/rainfallForecast.json");
        if (!file.exists()) {
            return new Message().error(500, "json文件缺失");
        }
        JSONObject jsonObject = JSONObject.parseObject(JSONUtil.readJSONObject(file, Charset.defaultCharset()).toString());


        //获取所有方案
        Map<String, String> fanMap = hfWebService.getAllModelNameList(userName);
        String fanAn = fanMap.keySet().stream().findFirst().get();

        Map<Calendar, Map<HFForeObj, Map<HFSchUnit, Map<String, Double>>>> map = hfWebService.getForeRainDataMap(userName, fanAn, 1, false);

        //
        List<String> basinNameList = Arrays.asList(basinName.split(","));

        for (String name : basinNameList) {
            List<JSONObject> list = getWatershedData(map, jsonObject, name);
            result.put(name, list);
        }


        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", result);
    }

    public static Message updateCatchmentRainfall(JSONObject params) throws Exception {

        //获取配置文件rainfallForecast.json
        File file = new File(System.getProperty("user.dir") + "/conf/forecast/rainfallForecast.json");
        if (!file.exists()) {
            return new Message().error(500, "json文件缺失");
        }
        JSONObject jsonObject = JSONObject.parseObject(JSONUtil.readJSONObject(file, Charset.defaultCharset()).toString());

        //将流域下的所有单元的雨量数据更新
        JSONObject basinData = params.getJSONObject("content");

        List<JSONObject> data = new ArrayList<>();

        for (String basinName : basinData.keySet()) {

            //获取流域下的所有单元
            List<String> unitIds = getAllUnitIds(jsonObject, basinName);

            JSONArray arr = basinData.getJSONArray(basinName);

            List<JSONObject> unitData = getUnitData(arr, unitIds);

            data.addAll(unitData);

        }


        //调用flood_updateByUnitData 修改单元面雨量

        params.put("data", data);
        return updateByUnitData(params);


    }


    private static List<JSONObject> getUnitData(JSONArray array, List<String> unitIds) {

        List<JSONObject> result = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            JSONObject node = array.getJSONObject(i);

            for (String unitId : unitIds) {

                JSONObject unitJSON = new JSONObject();
                unitJSON.putAll(node);
                unitJSON.put("id", unitId);

                result.add(unitJSON);
            }


        }

        return result;
    }

    private static List<String> getAllUnitIds(JSONObject jsonObject, String basinName) {

        List<String> unitIds = new ArrayList<>();
        //根据流域名称获取所有对应的单元
        JSONArray array = jsonObject.getJSONArray("features");

        Map<String, Integer> nodeArea = new HashMap<>();
        for (int i = 0; i < array.size(); i++) {

            JSONObject node = array.getJSONObject(i);
            JSONObject properties = node.getJSONObject("properties");

            if (StrUtil.equals(basinName, properties.getString("Basin"))) {
                String unitid = properties.getString("unitid");
                unitIds.add(unitid);
            }

        }


        return unitIds;
    }


    public static List<JSONObject> getWatershedData(Map<Calendar, Map<HFForeObj, Map<HFSchUnit, Map<String, Double>>>> map, JSONObject jsonObject, String basinName) {

        //根据流域名称获取所有对应的单元
        JSONArray array = jsonObject.getJSONArray("features");

        Map<String, Integer> nodeArea = new HashMap<>();
        for (int i = 0; i < array.size(); i++) {

            JSONObject node = array.getJSONObject(i);
            JSONObject properties = node.getJSONObject("properties");

            if (StrUtil.equals(basinName, properties.getString("Basin"))) {
                String unitid = properties.getString("unitid");
                int area = properties.getInteger("area");
                nodeArea.put(unitid, area);
            }

        }


        List<JSONObject> result = new ArrayList<>();
        for (Calendar calendar : map.keySet()) {
            //将Calendar转string
            String time = TimeUtil.CalendarToStringByFormat(calendar, "yyyy-MM-dd HH:mm:ss");

            JSONObject js = new JSONObject();

            js.put(TIME_STYLE, time);

            Map<HFForeObj, Map<HFSchUnit, Map<String, Double>>> mapOne = map.get(calendar);

            double sumV = 0;
            //总面积
            int properArea = 0;

            for (HFForeObj hFForeObj : mapOne.keySet()) {

                //添加表头数据
                JSONObject tr = new JSONObject();

                tr.put("label", hFForeObj.getName());

                Map<HFSchUnit, Map<String, Double>> v = mapOne.get(hFForeObj);

                Set<JSONObject> set = new LinkedHashSet<>();

                for (HFSchUnit hfSchUnit : v.keySet()) {

                    Map<String, Double> va = v.get(hfSchUnit);

                    String preStaForeID = hfSchUnit.getUnitPrepRegion().getPreStaForeID(); //倾向值
                    String preStaMaxForeID = hfSchUnit.getUnitPrepRegion().getPreStaMaxForeID();//上限值
                    String preStaMinForeID = hfSchUnit.getUnitPrepRegion().getPreStaMinForeID();//下限

                    if (nodeArea.containsKey(preStaForeID + "")) {
                        Double value = va.get("倾向值");
                        //面积
                        int area = nodeArea.get(preStaForeID + "");

                        sumV += (value * area);

                        //总面积
                        properArea += area;
                    }
                }


            }

            double sumValue = sumV / properArea;

            js.put("v", sumValue);

            result.add(js);
        }

        return result;
    }


    /************************** 智能体 Agent 专属接口 ************************************/
    /**
     * 1. 提取预报特征指标 (供智能体快速获取峰值、起涨时间等)
     */
    public static Message getStationForecastMetrics(JSONObject params) {
        String userName = params.getString("userName");
        String basinName = params.getString("ly");
        String foreObjName = params.getString("dx");
        String sectionName = params.getString("name");

        JSONObject result = new JSONObject();
        result.put("sectionName", sectionName);

        // 默认获取倾向值 (type=1)
        List<Integer> typeList = Collections.singletonList(1);
        // 实际逻辑：获取全局的断面，判断当前断面是否为龙头断面
        boolean isFirstSec = false;
        for (int i = 0; i < hfSectionList.size(); i++) {
            HFSection hfSection = hfSectionList.get(i);
            if (hfSection.getName().equals(sectionName)) {
                isFirstSec = hfSection.getSecClsType().equals(EnumConstant.HFSecClsType.firstSection);
                break; // 匹配到目标断面后直接跳出循环，提升执行效率
            }
        }
        // 获取预报序列
        Map<String, Map<String, Map<String, Object>>> secForecastMap =
                hfWebService.getSecForecastListMap(userName, basinName, foreObjName, sectionName, isFirstSec, typeList);

        if (MapUtil.isEmpty(secForecastMap)) {
            // 注意：根据规范，遥测设备故障或无数据时，统一标识为"缺数"
            result.put("status", "缺数");
            return new Message().ok(200, "success").addData("data", result);
        }

        double peakFlow = Double.MIN_VALUE;
        String peakTime = "";
        double startFlow = -1;
        String startTime = "";
        double totalVolume = 0d;

        // 提取 m_FPAvgRCQCal (计算流量) 序列
        for (Map<String, Map<String, Object>> schemeMap : secForecastMap.values()) {
            if (schemeMap.containsKey("m_FPAvgRCQCal")) {
                Map<Calendar, String> data = (Map<Calendar, String>) schemeMap.get("m_FPAvgRCQCal").get("data");
                for (Map.Entry<Calendar, String> entry : data.entrySet()) {
                    if (NumberUtil.isNumber(entry.getValue())) {
                        double flow = Double.parseDouble(entry.getValue());
                        String timeStr = DateUtil.formatDateTime(entry.getKey().getTime());

                        if (startFlow == -1) {
                            startFlow = flow;
                            startTime = timeStr;
                        }
                        if (flow > peakFlow) {
                            peakFlow = flow;
                            peakTime = timeStr;
                        }
                        totalVolume += flow * 3600; // 粗略积分算总水量
                    }
                }
                break;
            }
        }

        result.put("status", "正常");
        result.put("startTime", startTime);
        result.put("startFlow", startFlow);
        result.put("peakTime", peakTime);
        result.put("peakFlow", Double.parseDouble(new DecimalFormat("#.0").format(peakFlow)));
        result.put("maxIncrease", Double.parseDouble(new DecimalFormat("#.0").format(peakFlow - startFlow)));
        result.put("totalVolume", totalVolume);

        return new Message().ok(200, "success").addData("data", result);
    }

    /**
     * 2. 阈值分析 (超警/超保研判)
     */
    public static Message getThresholdAnalysis(JSONObject params) {
        String userName = params.getString("userName");
        String foreObjName = params.getString("dx");
        String sectionName = params.getString("name");

        // 调用现有接口获取调度限制信息 (通常包含防洪限制水位、警戒流量等)
        List<Map<String, Object>> limitList = hfWebService.getSecDispatchLimitedInfo(userName, foreObjName, sectionName);

        // 配合当前实测值与预测峰值进行比对计算 (此处为逻辑骨架)
        JSONObject result = new JSONObject();
        result.put("sectionName", sectionName);
        result.put("isExceed", false);
        result.put("exceedType", "无");

        if (CollUtil.isNotEmpty(limitList)) {
            double warningLimit = -1.0; // 初始化为 -1 表示未找到有效阈值
            String limitName = "";      // 记录匹配到的阈值中文名

            // 1. 遍历调度限制信息列表，寻找真实的阈值
            for (Map<String, Object> limitMap : limitList) {
                // 获取限制线的中文显示名称
                String showName = String.valueOf(limitMap.get("showName"));

                // 根据业务实际情况匹配关键字。由于对比的是 peakFlow(流量)，优先拦截流量相关的警戒线
                // 如果你们业务中叫法不同（比如叫 "防洪限制流量"），请在这里加上对应的关键字
                if (showName.contains("警戒") || showName.contains("保证") || showName.contains("汛限")) {

                    // 获取该限制线的时间序列数据
                    Object dataObj = limitMap.get("data");
                    if (dataObj instanceof Map) {
                        Map<Calendar, String> dataMap = (Map<Calendar, String>) dataObj;

                        // 阈值通常是一条水平的常量线，取第一个非空的有效数字即可
                        for (String valStr : dataMap.values()) {
                            if (cn.hutool.core.util.NumberUtil.isNumber(valStr)) {
                                warningLimit = Double.parseDouble(valStr);
                                limitName = showName;
                                break;
                            }
                        }
                    }
                }

                // 如果已经成功解析到了阈值，直接跳出循环
                if (warningLimit != -1.0) {
                    break;
                }
            }

            // 2. 获取大模型传来的当前预测峰值
            double currentForecastPeak = params.getDouble("peakFlow");

            // 3. 只有成功解析到真实阈值，才进行超阈判断
            if (warningLimit != -1.0) {
                // 将真实阈值和名称也扔给前端/智能体，方便大屏展示
                result.put("warningLimit", warningLimit);
                result.put("limitName", limitName);

                if (currentForecastPeak > warningLimit) {
                    result.put("isExceed", true);
                    result.put("exceedType", "超" + limitName); // 动态拼装，如 "超警戒流量"
                    // 保留一位小数，保持前端高精度显示的一致性
                    result.put("exceedAmount", Double.parseDouble(new DecimalFormat("#.0").format(currentForecastPeak - warningLimit)));
                }
            } else {
                result.put("status", "该断面未配置相关预警阈值参数");
            }
        }
        return new Message().ok(200, "success").addData("data", result);
    }

    /**
     * 3. 上下游拓扑关系查询 (供大模型解释"为什么风险高")
     */
    public static Message getBasinTopology(JSONObject params) {
        String sectionName = params.getString("name");

        // 此处应查询水文站网拓扑配置表
        // 由于依赖具体业务库结构，使用 JDBC/MyBatis 查询。返回相邻节点
        JSONObject topology = new JSONObject();
        topology.put("current", sectionName);
        topology.put("upstream", Arrays.asList("上游电站A", "上游控制断面B")); // 需替换为真实 DB 查询
        topology.put("downstream", Arrays.asList("下游保护区C"));
        topology.put("intervalBasin", "区间汇水单元X");

        return new Message().ok(200, "success").addData("data", topology);
    }

    /**
     * 4. 轮次对比服务 (通过 流域、对象、断面 自动寻址，对比上一版洪峰)
     */
    /**
     * 4. 轮次对比服务 (自动解析 queryParams，对比上一版洪峰)
     */
    public static Message compareWithLastForecast(JSONObject params) {
        // 🌟 修复 1：智能解包！完美适配您截图里嵌套在 queryParams 中的请求结构
        JSONObject actualParams = params.containsKey("queryParams") ? params.getJSONObject("queryParams") : params;

        String basinName = actualParams.getString("ly");
        String foreObjName = actualParams.getString("dx");
        String sectionName = actualParams.getString("name");
        String ybdt = actualParams.getString("ybdt");

        // 🌟 修复 2：使用 HashMap 代替 Fastjson 的 JSONObject！
        // 彻底杜绝 Spring Boot (Jackson) 在返回数据时报 HttpMediaTypeNotAcceptableException 的 406 错误！
        Map<String, Object> diffResult = new HashMap<>();

        if (StringUtils.isBlank(foreObjName) || StringUtils.isBlank(sectionName) || StringUtils.isBlank(ybdt)) {
            return new Message().error(500, "参数 dx(预报对象), name(断面名称) 或 ybdt(预报时间) 不能为空");
        }

        try {
            Calendar currentYbdt = TimeUtil.strToCalendarByFormat(ybdt, 99);

            // 🌟 修复 3：恢复使用原本代码风格的 ADXLD 和 HFIDX 表名，防止底层 DBManager 找不到表
            // ================= 1. 查询当前轮次的预报序列 =================
            String currentSql = "SELECT ADID, T, DT, D, YBDT FROM ADXLD " +
                    "WHERE YBDT = ? " +
                    "AND ADID IN (SELECT ADID FROM HFIDX WHERE FOREOBJNAME = ? AND SECNAME = ?) " +
                    "ORDER BY DT ASC";

            List<Object> currentParams = new ArrayList<>();
            currentParams.add(currentYbdt);
            currentParams.add(foreObjName);
            currentParams.add(sectionName);
            List<ADXLD> currentList = DBManager.executeSql(currentSql, ADXLD.class, currentParams.toArray(), "wds");

            // ================= 2. 查询上一轮次的预报序列 =================
            String lastSql = "SELECT ADID, T, DT, D, YBDT FROM ADXLD " +
                    "WHERE ADID IN (SELECT ADID FROM HFIDX WHERE FOREOBJNAME = ? AND SECNAME = ?) " +
                    "AND YBDT = (" +
                    "    SELECT MAX(YBDT) FROM ADXLD " +
                    "    WHERE YBDT < ? " +
                    "    AND ADID IN (SELECT ADID FROM HFIDX WHERE FOREOBJNAME = ? AND SECNAME = ?)" +
                    ") ORDER BY DT ASC";

            List<Object> lastParams = new ArrayList<>();
            lastParams.add(foreObjName);
            lastParams.add(sectionName);
            lastParams.add(currentYbdt);
            lastParams.add(foreObjName);
            lastParams.add(sectionName);
            List<ADXLD> lastList = DBManager.executeSql(lastSql, ADXLD.class, lastParams.toArray(), "wds");

            // ================= 3. 数据校验 =================
            if (CollUtil.isEmpty(currentList)) {
                diffResult.put("status", "当前轮次无预报数据");
                // 🌟 修复 4：统一使用您代码里常用的 666 作为成功状态码
                return new Message().ok(666, "success").addData("data", diffResult);
            }
            if (CollUtil.isEmpty(lastList)) {
                diffResult.put("status", "无上一版预报数据");
                return new Message().ok(666, "success").addData("data", diffResult);
            }

            // ================= 4. 提取两版的洪峰特征 =================
            double currentPeakFlow = 0.0;
            Calendar currentPeakTime = null;
            for (ADXLD data : currentList) {
                if (data.getD() != null && data.getD() > currentPeakFlow) {
                    currentPeakFlow = data.getD();
                    currentPeakTime = data.getDt();
                }
            }

            double lastPeakFlow = 0.0;
            Calendar lastPeakTime = null;
            String lastYbdtStr = "";
            for (ADXLD data : lastList) {
                if (data.getD() != null && data.getD() > lastPeakFlow) {
                    lastPeakFlow = data.getD();
                    lastPeakTime = data.getDt();
                    if (StringUtils.isBlank(lastYbdtStr) && data.getYbdt() != null) {
                        lastYbdtStr = TimeUtil.CalendarToStringByFormat(data.getYbdt(), "yyyy-MM-dd HH:mm:ss");
                    }
                }
            }

            // ================= 5. 计算对比差值 =================
            DecimalFormat df = new DecimalFormat("#.0");
            diffResult.put("status", "正常");
            diffResult.put("lastYbdt", lastYbdtStr);

            // 5.1 峰值差计算
            double flowDiff = currentPeakFlow - lastPeakFlow;
            String flowDiffStr = (flowDiff > 0 ? "+" : "") + df.format(flowDiff);
            diffResult.put("currentPeakFlow", Double.parseDouble(df.format(currentPeakFlow)));
            diffResult.put("lastPeakFlow", Double.parseDouble(df.format(lastPeakFlow)));
            diffResult.put("peakFlowDiff", flowDiffStr);
            diffResult.put("peakFlowDiffValue", Double.parseDouble(df.format(flowDiff)));

            // 5.2 峰现时间偏差计算
            if (currentPeakTime != null && lastPeakTime != null) {
                diffResult.put("currentPeakTime", TimeUtil.CalendarToStringByFormat(currentPeakTime, "yyyy-MM-dd HH:mm:ss"));
                diffResult.put("lastPeakTime", TimeUtil.CalendarToStringByFormat(lastPeakTime, "yyyy-MM-dd HH:mm:ss"));

                long timeDiffMs = currentPeakTime.getTimeInMillis() - lastPeakTime.getTimeInMillis();
                long timeDiffHours = timeDiffMs / (1000 * 3600);

                if (timeDiffHours > 0) {
                    diffResult.put("peakTimeShift", "推迟 " + timeDiffHours + " 小时");
                } else if (timeDiffHours < 0) {
                    diffResult.put("peakTimeShift", "提前 " + Math.abs(timeDiffHours) + " 小时");
                } else {
                    diffResult.put("peakTimeShift", "时间无变化");
                }
            } else {
                diffResult.put("peakTimeShift", "数据缺失");
            }

            // 5.3 风险趋势推断
            double fluctuationRatio = 0.05;
            if (flowDiff > lastPeakFlow * fluctuationRatio) {
                diffResult.put("trendConclusion", "洪峰显著放大，风险升高");
            } else if (flowDiff < -lastPeakFlow * fluctuationRatio) {
                diffResult.put("trendConclusion", "洪峰明显减弱，风险降低");
            } else {
                diffResult.put("trendConclusion", "两次预报结果基本一致");
            }

            return new Message().ok(666, "success").addData("data", diffResult);

        } catch (Exception e) {
            e.printStackTrace();
            return new Message().error(500, "轮次对比计算异常：" + e.getMessage());
        }
    }

    /**
     * 智能体/单站专属接口：汇总单站的统计信息(top)与时间序列数据(bottom)
     */
    public static Message getSingleStationCombinedData(JSONObject params) {
        Map<String, Object> result = new HashMap<>();

        // 1. 获取前端传来的目标单站参数 dx
        String targetDx = params.getString("dx");

        if (StringUtils.isBlank(targetDx)) {
            return new Message().error(500, "参数 dx(预报断面/预报对象) 不能为空");
        }

        // 2. 获取当前方案下所有的统计信息集合
        Map mapTypes = JSON.parseObject(params.toJSONString());
        List<Map<String, String>> allList = HFWebService.getSingleResultMapList(mapTypes, defaulttype);

        // 3. 核心过滤：根据 dx 进行精准匹配，只保留该站的统计信息
        List<Map<String, String>> filteredTopList = new ArrayList<>();
        if (CollUtil.isNotEmpty(allList)) {
            for (Map<String, String> m : allList) {
                // 根据代码上下文推测，站名对应的 key 通常是 "预报断面" 或 "预报对象"
                String secName = m.get("预报断面");
                if (StringUtils.isBlank(secName)) {
                    secName = m.get("预报对象");
                }

                // 只有站名匹配的才放进行李箱
                if (StrUtil.equals(targetDx, secName)) {
                    filteredTopList.add(m);
                }
            }
        }

        // 将过滤后的单站统计信息放入 top
        result.put("top", filteredTopList);

        // 4. 汇总该单站的时间序列数据 (bottom)
        // 由于一个站点可能有多个预报序列(例如：流量、水位)，我们将它们按结果类型分类汇总
        Map<String, Map<String, List<JSONObject>>> buttomData = new HashMap<>();

        if (CollUtil.isNotEmpty(filteredTopList)) {
            for (Map<String, String> m : filteredTopList) {
                JSONObject json = (JSONObject) JSONObject.toJSON(m);

                // 复用你原有的 getResultDataByTime 获取时间序列 (包含 tableHeader 和 tableData)
                Map<String, List<JSONObject>> timeDataMap = getResultDataByTime(json);

                // 使用 "预报结果类型" (如：流量、水位) 作为 key 进行嵌套存放
                String resType = m.get("预报结果类型");
                if (StringUtils.isBlank(resType)) {
                    resType = "default_type";
                }

                buttomData.put(resType, timeDataMap);
            }
        }

        result.put("buttom", buttomData);

        return new Message().ok(666, "success").addData("data", result);
    }


    public static Message readAutomatic(JSONObject params) {

        Map<String, Object> map = new HashMap<>();
        //读取HFSchemeConf.xml
        Document document = XmlUtil.readXML(System.getProperty("user.dir") + "/conf/forecast/HFSchemeConf.xml");
        String xmlStr = XmlUtil.toStr(document);
        JSONObject json = JSONObject.parseObject(JSONUtil.parseFromXml(xmlStr).toString());
        //获取断面列表
        JSONObject scheme = json.getJSONObject("foreSchemeSet").getJSONObject("scheme");
        JSONArray arr = scheme.getJSONObject("basin").getJSONObject("watershed").getJSONObject("course").getJSONArray("foreObj");

        List<JSONObject> crossSection = new ArrayList<>();

        for (int i = 0; i < arr.size(); i++) {
            JSONObject jsonObject = arr.getJSONObject(i);
            JSONObject js = new JSONObject();
            js.put("name", jsonObject.getString("name"));

            Object obj = jsonObject.get("modelScheme");
            if (obj instanceof JSONObject) {
                js.put("isAutoCalc", ((JSONObject) obj).getBoolean("isAutoCalc"));
            } else if (obj instanceof JSONArray) {
                js.put("isAutoCalc", ((JSONArray) obj).getJSONObject(0).getBoolean("isAutoCalc"));
            }
            crossSection.add(js);
        }
        map.put("crossSection", crossSection);

        JSONObject autoforeset = scheme.getJSONObject("autoforeset");
        //计算延迟时间
        map.put("delaymulite", autoforeset.getIntValue("delaymulite"));
        //计算开始时刻
        map.put("calcHour", autoforeset.getIntValue("calcHour"));
        //计算间隔
        map.put("frequency", autoforeset.getIntValue("frequency"));

        Document winDocument = XmlUtil.readXML(System.getProperty("user.dir") + "/conf/forecast/HFWindowConf.xml");
        String winXmlStr = XmlUtil.toStr(winDocument);
        JSONObject jsonObject = JSONObject.parseObject(JSONUtil.parseFromXml(winXmlStr).toString());

        JSONArray forecastPeriodArr = jsonObject.getJSONObject("window").getJSONObject("HFWinPanelShowConfig").getJSONObject("HFWinForeObjAndConditionConfig").getJSONObject("initConfig").getJSONArray("forecastPeriod");

        for (int i = 0; i < forecastPeriodArr.size(); i++) {
            JSONObject object = forecastPeriodArr.getJSONObject(i);
            if (StrUtil.equals(object.getString("timeType"), "RSHour")) {
                map.put("value", object.getIntValue("value"));
            }


        }


        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", map);
    }

    public static Message automaticSetting(JSONObject params) throws DocumentException {
        JSONObject content = params.getJSONObject("content");
        //计算延迟时间
        String delaymulite = content.getString("delaymulite");
        //计算开始时刻
        String calcHour = content.getString("calcHour");
        //计算间隔
        String frequency = content.getString("frequency");
        //预报时段长度
        String value = content.getString("value");

        List<JSONObject> crossList = content.getJSONArray("crossSection").toJavaList(JSONObject.class);

        String path = System.getProperty("user.dir") + "/conf/forecast/HFSchemeConf.xml";
        //读取HFSchemeConf.xml
        Document document = XmlUtil.readXML(path);
        String xmlStr = XmlUtil.toStr(document);
        JSONObject json = JSONObject.parseObject(JSONUtil.parseFromXml(xmlStr).toString());
        //获取断面列表
        JSONObject scheme = json.getJSONObject("foreSchemeSet").getJSONObject("scheme");
        JSONArray arr = scheme.getJSONObject("basin").getJSONObject("watershed").getJSONObject("course").getJSONArray("foreObj");

        for (int i = 0; i < arr.size(); i++) {
            JSONObject jsonObject = arr.getJSONObject(i);

            boolean isAutoCalc = crossList.get(i).getBoolean("isAutoCalc");

            Object obj = jsonObject.get("modelScheme");
            if (obj instanceof JSONObject) {
                jsonObject.getJSONObject("modelScheme").put("isAutoCalc", isAutoCalc);
            } else if (obj instanceof JSONArray) {
                JSONArray modelArr = jsonObject.getJSONArray("modelScheme");
                for (int j = 0; j < modelArr.size(); j++) {
                    modelArr.getJSONObject(j).put("isAutoCalc", isAutoCalc);
                }
            }
        }

        JSONObject autoforeset = scheme.getJSONObject("autoforeset");
        //计算延迟时间
        autoforeset.put("delaymulite", delaymulite);
        //计算开始时刻
        autoforeset.put("calcHour", calcHour);
        //计算间隔
        autoforeset.put("frequency", frequency);

        cn.hutool.json.JSON jsonObject = JSONUtil.parse(json);
        final String s = JSONUtil.toXmlStr(jsonObject);
        Document doc = XmlUtil.parseXml(s);
        XmlUtil.toFile(doc, path, "UTF-8");

        String winPath = System.getProperty("user.dir") + "/conf/forecast/HFWindowConf.xml";
        Document winDocument = XmlUtil.readXML(winPath);
        String winXmlStr = XmlUtil.toStr(winDocument);
        JSONObject js = JSONObject.parseObject(JSONUtil.parseFromXml(winXmlStr).toString());

        JSONArray forecastPeriodArr = js.getJSONObject("window").getJSONObject("HFWinPanelShowConfig").getJSONObject("HFWinForeObjAndConditionConfig").getJSONObject("initConfig").getJSONArray("forecastPeriod");

        for (int i = 0; i < forecastPeriodArr.size(); i++) {

            JSONObject object = forecastPeriodArr.getJSONObject(i);

            if (StrUtil.equals(object.getString("timeType"), "RSHour")) {
                object.put("value", value);
            }
        }
        cn.hutool.json.JSON jsonObj = JSONUtil.parse(js);
        String sObj = JSONUtil.toXmlStr(jsonObj);
        // 解析XML前替换非法实体
        sObj = sObj.replace("&sup3;", "³"); // 处理 sup3
        sObj = sObj.replace("&sup2;", "²");  // 核心修复：sup2 → ²
        // 可选：补充其他常见实体（如需要）
        sObj = sObj.replace("&nbsp;", " ");
        sObj = sObj.replace("&copy;", "©");

        // 安全解析
        Document docObj = XmlUtil.parseXml(sObj);
        XmlUtil.toFile(docObj, winPath, "UTF-8");

//        new FloodResults().init();

        //先关闭
        HFAutoForeFloodService.shutDownService();
        //再启动
        HFAutoForeFloodService.startService();

        return new Message().ok(HttpStatus.HTTP_OK, "success");
    }

    public static Message getTreeByChanSha(JSONObject params) throws Exception {

        String YBT = params.getString("YBT");
        String YBDT = params.getString("YBDT");
        String YBR = params.getString("YBR");
        Map<String, Object> result = new HashMap<>();
        List<HFIdx> hfList = new ArrayList<>();
        if (StrUtil.isNotEmpty(YBR)) {
            Calendar ybtStr = RSTime.transStrToTime(YBT, RSTime.RSTimeFormat.LINE, true);
            Calendar ybdtStr = RSTime.transStrToTime(YBDT, RSTime.RSTimeFormat.LINE, true);
            hfList = HFDatabaseDoc.readHfidxBS(ybtStr, ybdtStr, YBR);
        }

        String path = System.getProperty("user.dir") + "/conf/forecast/ResultManagement.xml";
        //读取HFSchemeConf.xml
        Document document = XmlUtil.readXML(path);
        String xmlStr = XmlUtil.toStr(document);
        JSONObject json = JSONObject.parseObject(JSONUtil.parseFromXml(xmlStr).toString());

        JSONObject basin = json.getJSONObject("resultManagementSet").getJSONObject("basin");
        JSONObject parent = new JSONObject();
        parent.put("name", basin.getString("bsnName"));
        List<JSONObject> tree = new ArrayList<>();
        List<JSONObject> arr = basin.getJSONArray("foreObj").toJavaList(JSONObject.class);
        //超汛限
        int exceedingFloodLimit = 0;
        //超堰顶
        int superDamCrest = 0;

        for (JSONObject jsonObject : arr) {
            String name = jsonObject.getString("Name");
            double controlLevel = jsonObject.getDouble("controlLevel");
            double weirCrestElevation = jsonObject.getDouble("weirCrestElevation");

            if (CollUtil.isNotEmpty(hfList)) {
                Map<Long, HFIdx> hfMap = hfList.stream().filter(x -> StrUtil.equals(x.getForeObjName(), name)).collect(Collectors.toMap(x1 -> Long.parseLong(x1.getAdid()), x -> x));

                if (MapUtil.isNotEmpty(hfMap)) {
                    jsonObject.put("name", name);
                    jsonObject.put("id", jsonObject.getString("Id"));
                    Object obj = jsonObject.get("modelScheme");
                    if (obj instanceof JSONObject) {
                        JSONObject modelScheme = jsonObject.getJSONObject("modelScheme");
                        modelScheme.put("name", modelScheme.getString("modelSchName"));
                        modelScheme.put("id", modelScheme.getString("modelSchID"));
                        List<JSONObject> modelSchemeList = new ArrayList<>();
                        modelSchemeList.add(modelScheme);
                        jsonObject.put("children", modelSchemeList);

                        Long adId = modelScheme.getLong("forecastStageID");
                        HFIdx hfIdx = hfMap.get(adId);
                        if (hfIdx != null && hfIdx.getHffl() > controlLevel) {
                            exceedingFloodLimit++;
                        }
                        if (hfIdx != null && hfIdx.getHffl() > weirCrestElevation) {
                            superDamCrest++;
                        }
                    } else if (obj instanceof JSONArray) {
                        List<JSONObject> modelSchemeList = jsonObject.getJSONArray("modelScheme").toJavaList(JSONObject.class);

                        for (JSONObject modelScheme : modelSchemeList) {
                            modelScheme.put("name", modelScheme.getString("modelSchName"));
                            modelScheme.put("id", modelScheme.getString("modelSchID"));
                        }
                        jsonObject.put("children", modelSchemeList);
                    }


                }

            }

        }

        parent.put("children", arr);
        tree.add(parent);

        result.put("tree", tree);
        result.put("exceedingFloodLimit", exceedingFloodLimit);
        result.put("superDamCrest", superDamCrest);

        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", result);
    }
    public static Message getFlowLevelRainfallByCS(JSONObject params) {

        long forecastInflowID = params.getLong("forecastInflowID");
        long forecastStageID = params.getLong("forecastStageID");
        String ybt = params.getString("YBT");
        String ybdt = params.getString("YBDT");

        Calendar startCal = DateUtil.calendar(DateUtil.parseDateTime(ybt));
        Calendar endCal = DateUtil.calendar(DateUtil.parseDateTime(ybdt));
        String mark = "hf_read_adxld_bs";

        // 1. 并行查询 (节省 1.5 秒)
        CompletableFuture<List<ADXLD>> flowListFuture = CompletableFuture.supplyAsync(() -> {
            Object[] paramFlow = new Object[]{forecastInflowID, startCal, endCal};
            return DBManager.getTable(mark, ADXLD.class, paramFlow);
        });

        CompletableFuture<List<ADXLD>> stageListFuture = CompletableFuture.supplyAsync(() -> {
            Object[] paramStage = new Object[]{forecastStageID, startCal, endCal};
            return DBManager.getTable(mark, ADXLD.class, paramStage);
        });

        List<ADXLD> flowList = flowListFuture.join();
        List<ADXLD> stageList = stageListFuture.join();

        // 2. 构建 Map：使用 Calendar 的 getTimeInMillis() 获取 Long 型时间戳
        Map<Long, Double> levelMap = new HashMap<>(stageList.size());
        if (CollUtil.isNotEmpty(stageList)) {
            for (ADXLD x : stageList) {
                if (x.getDt() != null) {
                    // 修复点 1：Calendar 获取 long 时间戳用 getTimeInMillis()
                    levelMap.put(x.getDt().getTimeInMillis(), x.getD());
                }
            }
        }

        // 3. 组装结果
        List<Map<String, Object>> answer = new ArrayList<>(flowList.size());
        for (ADXLD adXLD : flowList) {
            Map<String, Object> row = new HashMap<>(8);

            String time = "";
            Double levelValue = null;

            if (adXLD.getDt() != null) {
                // 修复点 2：先用 getTime() 将 Calendar 转为 Date，再格式化
                time = DateUtil.formatDateTime(adXLD.getDt().getTime());
                // 修复点 3：同样用 getTimeInMillis() 去 Map 里精准极速匹配
                levelValue = levelMap.get(adXLD.getDt().getTimeInMillis());
            }

            row.put(TIME_STYLE, time);
            row.put("flow", adXLD.getD());
            row.put("level", levelValue);
            row.put("rain", adXLD.getFp());

            answer.add(row);
        }

        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", answer);

        /*long forecastInflowID = params.getLong("forecastInflowID");
        long forecastStageID = params.getLong("forecastStageID");
        String ybt = params.getString("YBT");
        String ybdt = params.getString("YBDT");

        Object[] param = new Object[]{forecastInflowID, DateUtil.calendar(DateUtil.parseDateTime(ybt)), DateUtil.calendar(DateUtil.parseDateTime(ybdt))};
        String mark = "hf_read_adxld_bs";
        List<ADXLD> flowList = DBManager.getTable(mark, ADXLD.class, param);

        param[0] = forecastStageID;
        List<ADXLD> stageList = DBManager.getTable(mark, ADXLD.class, param);
        Map<String, Double> map = new HashMap<>();
        if (CollUtil.isNotEmpty(stageList)) {
            map = stageList.stream().collect(Collectors.toMap(x -> DateUtil.formatDateTime(DateUtil.date(x.getDt())), x2 -> x2.getD(), (v1, v2) -> v2));
        }

        List<JSONObject> answer = new ArrayList<>();
        for (ADXLD adXLD : flowList) {

            JSONObject js = new JSONObject();
            String time = DateUtil.formatDateTime(DateUtil.date(adXLD.getDt()));
            js.put(TIME_STYLE, time);
            js.put("flow", adXLD.getD());
            js.put("level", map.get(time));
            js.put("rain", adXLD.getFp());
            answer.add(js);
        }

        return new Message().ok(HttpStatus.HTTP_OK, "success").addData("content", answer);*/
    }


}
