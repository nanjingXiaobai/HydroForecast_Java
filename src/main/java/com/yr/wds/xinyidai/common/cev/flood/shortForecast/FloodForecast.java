package com.yr.wds.xinyidai.common.cev.flood.shortForecast;

import com.alibaba.fastjson.JSONObject;
import com.nari.slsd.hydro.backend.HFWebService;
import com.yr.wds.xinyidai.common.cev.flood.util.Message;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.io.File;

@Service
public class FloodForecast {


    private static int defaulttype;
    @Value("${type}")
    private int type;

    @PostConstruct
    public void init() {
        this.defaulttype = type;
    }

    public static Object serviceSwitch(String query_flag, JSONObject query_params) throws Exception {
        Object return_data = new Object();
        switch (query_flag) {

            /****************************预报计算*************************/
            case "flood_first_init":                        //打开页面
                return_data = FloodResults.firstInit(query_params);
                break;
            case "flood_isMultiSourceWeightedRainEnabled": //查询当前项目是否启用多产品预报降雨加权
                return_data = FloodResults.isMultiSourceWeightedRainEnabled(query_params);
                break;
            case "flood_getAllFutureRainSource":            //查询真实降雨源及运行时虚拟源
                return_data = FloodResults.getAllFutureRainSource(query_params);
                break;
            case "flood_getCurrentWeightedRainWeights":     //查询当前用户默认或上次成功使用的权重
                return_data = FloodResults.getCurrentWeightedRainWeights(query_params);
                break;
            case "flood_readWeightedRainDataBySubtype":     //提交新权重并重新计算多产品预报降雨
                return_data = FloodResults.readWeightedRainDataBySubtype(query_params);
                break;
            case "flood_default":                           //页面静态数据
                return_data = FloodResults.defaultData(query_params);
                break;
            case "flood_initReadConditions":        //预报开始时间、开始时段设置到预报的模型中
                return_data = FloodResults.initReadConditions(query_params);
                break;
            case "flood_init":                              //初始化
                return_data = FloodResults.init(query_params);
                break;
            case "flood_historical":                        //单站历史数据交互
                return_data = FloodResults.getHistoricalData(query_params);
                break;
            case "flood_update":                            //单站历史数据修改
                return_data = FloodResults.updateHistoricalData(query_params);
                break;
            case "flood_calculation":                       //预报计算
                return_data = FloodResults.floodCalculation(query_params,true);
                break;
            case "flood_achievement_display":               //预报成果展示
                return_data = FloodResults.achievementDisplay(query_params);
                break;
            case "flood_updateForecast":                    //更新预报界面序列展示控制策略
                return_data = FloodResults.updateForecast(query_params);
                break;
            case "flood_achievement_Simulation":            //仿真计算
                return_data = FloodResults.simulation(query_params);
                break;
            case "flood_achievement_update":                //修改指定预报方案下预报断面的某一条预报序列
                return_data = FloodResults.achievementUpdate(query_params);
                break;
            case "flood_data_save":                         //结果保存
                return_data = FloodResults.dataSave(query_params);
                break;
            case "flood_rainfall_data":                     //获取某个流域下的所有单元的面雨量历史数据
                return_data = FloodResults.getRainfallByLy(query_params);
                break;
            case "flood_getHisRegionRainMap":               //22.获取某个流域下的所有区间的面雨量历史数据
                return_data = FloodResults.getHisRegionRainMap(query_params);
                break;
            case "flood_small_hydro_references":          //小水电可选参考电站
                return_data = new SmallHydroForecastQuery(FloodResults.hfWebService).references(query_params);
                break;
            case "flood_small_hydro_calculate":           //按参考电站校正流量及系数派生曲线
                return_data = new SmallHydroForecastQuery(FloodResults.hfWebService).calculate(query_params);
                break;
            case "flood_station_rainfall":                //当前电站所属区域的雨量站实测数据
                return_data = new StationRainfallQuery(FloodResults.hfWebService).query(query_params);
                break;
            case "flood_rainfall_RainData":                 //获取某一个流域指定预报方案的雨量站实测数据
                return_data = FloodResults.getHisPreRainDataMap(query_params);
                break;
            case "flood_rainfall_source":                   //获取某个流域下所有单元的面雨量预报降雨数据 //czc修改 该接口现在作用只是用来切换降雨预报源
                return_data = FloodResults.getRainfallBySource(query_params);
                break;
            case "flood_getRainfall_bySource":                   //获取某个流域下所有单元的面雨量预报降雨数据  //czc修改 新增接口现在作用才是获取某个流域下所有单元的面雨量预报降雨数据
                return_data = FloodResults.getRainfallDataBySource(query_params);
                break;
            case "flood_getUnitData":                        //获取某个单元下的所有雨量站信息(实测或预报)
                return_data = FloodResults.getHistoryForecast(query_params);
                break;
            case "flood_waterDeficiency":                     //47.获取当前流域下所有单元的土壤缺水量
                return_data = FloodResults.waterDeficiency(query_params);
                break;
            case "flood_calculateTraffic":                     //48.获取当前流域下所有单元的单元的计算流量
                return_data = FloodResults.calculateTraffic(query_params);
                break;
            case "flood_basinSurfaceRainfall":                 //33.获取流域面雨量 实测or预报
                return_data = FloodResults.basinSurfaceRainfall(query_params);
                break;
            case "flood_updateSurfaceRainfall":                 //修改流域面雨量 实测or预报
                return_data = FloodResults.updateSurfaceRainfall(query_params);
                break;
            case "flood_updateByUnitData":                   //修改某个单元的预报雨量
                return_data = FloodResults.updateByUnitData(query_params);
                break;
            case "flood_modifyRegionForeRainData":
                return_data = FloodResults.modifyRegionForeRainData(query_params);
                break;
            case "flood_allSecForeStaticMap":                    //获取所有断面的预报统计信息
                return_data = FloodResults.getAllSecForeStaticMap(query_params);
                break;
            case "flood_modifyRainfall":                        //修改实测（面雨量）or（雨量站）
                return_data = FloodResults.updateModifyRainfall(query_params);
                break;
            case "flood_setMode":                               //设置单个断面的水库调度模式
                return_data = FloodResults.floodSetMode(query_params);
                break;
            case "flood_regulation":                            //水库调洪调度
                return_data = FloodResults.regulation(query_params);
                break;
            case "flood_reservoirInteraction":                  //水库调度交互
                return_data = FloodResults.reservoirInteraction(query_params);
                break;
            case "flood_boundaryInteraction":                   //边界流量查询，表格结构同水库交互
                return_data = new BoundaryFlowInteraction(FloodResults.hfWebService).query(query_params);
                break;
            case "flood_refreshBoundaryMethod":                 //设置单个边界方法并刷新未来流量；随后调用boundaryInteraction查询
                return_data = new BoundaryFlowInteraction(FloodResults.hfWebService).refreshMethod(query_params);
                break;
            case "flood_updateBoundaryInteraction":             //按预报对象、边界断面、时刻修改预报期流量
                return_data = new BoundaryFlowInteraction(FloodResults.hfWebService).update(query_params);
                break;
            case "flood_updateInitialWater":                    //39.水库调度交互-修改水库断面时段初水位
                return_data = FloodResults.updateInitialWater(query_params);
                break;
            case "flood_updateReservoirInteraction":            //修改水库断面未来的出库流量或者是水位
                return_data = FloodResults.updateReservoirInteraction(query_params);
                break;
            case "flood_aSetOfProcesses":
                return_data = FloodResults.aSetOfProcesses(query_params);
                break;
            case "flood_selectDataForCalculation":
                return_data=FloodResults.selectDataForCalculation(query_params);
                break;
            case "flood_carryingCapacity":                                        //进行承洪能力分析
                return_data=FloodResults.carryingCapacity(query_params);
                break;
            case "flood_updatelnitialWater":                                        //进行承洪能力分析
                return_data=FloodResults.updateInitialWater(query_params);
                break;
            case "flood_getBasinFlow": //流域流量统计面板数据
                return_data = FloodResults.getBasinFlow(query_params);
                break;
            case "flood_precisionEvaluation":   //精度评定
                return_data = FloodResults.precisionEvaluation(query_params);
                break;


            case "flood_runoffParam":                //获取某个流域下的所有单元的产流参数
                return_data=FloodResults.runoffParam(query_params);
                break;
            case "flood_updateRunoffParam":                                 //获取某个流域下的所有单元的产流参数
                return_data=FloodResults.updateRunoffParam(query_params);
                break;
            case "flood_getNWPProductInfo":                                 //获取当前获取到的预报降雨产品的时间信息
                return_data=FloodResults.getNWPProductInfo(query_params);
                break;

            /****************************方案管理***************************/
            case "flood_result_forecasters":                //获取数据库中的所有预报员集合
                return_data = new Message().ok(666, "success").addData("data", HFWebService.getAllYbrList(defaulttype));
                break;
            case "flood_result_select":                     //根据筛选条件查询范围内符合的所有预报方案
                return_data = FloodResults.selectResult(query_params);
                break;
            case "flood_result_information":                //根据选中的一条预报方案，展示该方案中所有预报序列的统计信息
                return_data = FloodResults.selectInformation(query_params);
                break;
            case "flood_result_information_new":            //智能体专用：兼容CS保存的HFIDX/HFDATA结果，不影响原结果管理接口
                return_data = FloodResultInformationNew.selectInformation(query_params, defaulttype);
                break;
            case "flood_saved_plan_all":                    // 一次读取选中已保存方案的全部断面和成果
                return_data = new SavedForecastPlanQuery().query(query_params, defaulttype);
                break;
            case "flood_saved_plan_list":                   // 按存库模型方案描述列出可选成果方案
                return_data = new SavedForecastPlanListQuery().query(query_params, defaulttype);
                break;
            case "flood_resultData_byTime_new":             //智能体专用：选择预报序列后继续使用CS兼容明细读取
                return_data = FloodResultInformationNew.selectResultDataByTime(query_params, defaulttype);
                break;
            case "flood_resultData_byTime":                 //根据选中方案的某一个预报序列返回时间序列值
                return_data = new Message().ok(666, "success").addData("data", FloodResults.getResultDataByTime(query_params));
                //return_data = new Message().ok(666, "success").addData("data", "");
                break;

            /****************************乌江结果管理-站点预报过程查看***************************/
            case "flood_stationProcess_config":              //乌江结果管理-站点预报过程页面配置
                return_data = WujiangStationProcessResult.config(query_params);
                break;
            case "flood_stationProcess_tree":                //乌江结果管理-站点预报过程序列树
                return_data = WujiangStationProcessResult.tree(query_params);
                break;
            case "flood_stationProcess_options":             //乌江结果管理-站点预报过程筛选项
                return_data = WujiangStationProcessResult.options(query_params);
                break;
            case "flood_stationProcess_query":               //乌江结果管理-站点预报过程查询
                return_data = WujiangStationProcessResult.query(query_params);
                break;
            case "flood_doDeleteResult":                    //39.结果管理-删除某一个预报制作时间下的预报方案及数据
                return_data = FloodResults.doDeleteResultList(query_params);
                break;
            case "flood_doDeleteSingleResult":                    //39.结果管理-删除某一个预报制作时间下某一个断面的预报方案及数据
                return_data = FloodResults.doDeleteSingleResult(query_params);
                break;
            case "flood_getPreStationListByUnit":              //获取获取单元下的所有雨量站
                return_data = FloodResults.getPreStationListByUnit(query_params);
                break;
            case "flood_getAllRegionForeRainMap":               //32.获取某个流域下所有区间的面预报降雨序列
                return_data = FloodResults.getAllRegionForeRainMap(query_params);
                break;

            /**************************预报设置*****************************/
            case "flood_getForecastSettings":               //获取设置数据
                return_data = FloodResults.getForecastSettings(query_params);
                break;
            case "flood_getForecastModification":          //修改设置数据
                return_data = FloodResults.getForecastModification(query_params);
                break;
            case "flood_getFloodAnalysisDefaultLevel":      //51.获取承洪能力分析的默认水位
                return_data = FloodResults.getFloodAnalysisDefaultLevel(query_params);
                break;

            /**************************自动设置************************************/
            case "flood_readAutomatic":
                return_data = FloodResults.readAutomatic(query_params);
                break;
            case "flood_automaticSetting":
                return_data = FloodResults.automaticSetting(query_params);
                break;

            /**************************长沙定制************************************/
            case "flood_getTree":
                return_data = FloodResults.getTreeByChanSha(query_params);
                break;
            case "flood_getFlowLevelRainfallByCS":
                return_data = FloodResults.getFlowLevelRainfallByCS(query_params);
                break;

            /*****************************昌吉结果管理***************************/
            case "flood_getDataByTime":
                return_data = FloodResults.floodGetDataByTime(query_params);
                break;
            case "flood_selectByOne":
                return_data = FloodResults.floodSelectByOne(query_params);
                break;
            case "flood_selectAllDataTypeById":
                return_data = FloodResults.selectAllDataTypeById(query_params);
                break;

             /**************************大模型************************************/
            case "flood_modelComputation":
                return_data = FloodResults.modelComputation(query_params);
                break;
            /**************************防洪推演************************************/

            case "flood_deductionInit":         //获取流域面雨量(防洪推演)
                return_data = FloodResults.deductionInit(query_params);
                break;
            case "flood_catchmentRainfall":         //跟流域获取流域面雨量(防洪推演)
                return_data = FloodResults.catchmentRainfall(query_params);
                break;
            case "flood_updateCatchmentRainfall":         //修改流域面雨量(防洪推演)
                return_data = FloodResults.updateCatchmentRainfall(query_params);
                break;

            /************************** 智能体 Agent 专属接口 ************************************/

            case "flood_achievement_display_all":               //预报成果展示-多站数据传输-czc
                return_data = FloodResults.achievementDisplayAll(query_params);
                break;
            case "agent_get_metrics":               // 1. 单站/多站预报特征提取
                return_data = FloodResults.getStationForecastMetrics(query_params);
                break;
            case "agent_get_threshold":             // 2. 阈值实时对比
                return_data = FloodResults.getThresholdAnalysis(query_params);
                break;
            case "agent_get_topology":              // 3. 上下游拓扑关系查询
                return_data = FloodResults.getBasinTopology(query_params);
                break;
            case "flood_agent_compare_last":              // 4. 轮次对比服务
                return_data = FloodResults.compareWithLastForecast(query_params);
                break;

            case "flood_single_station_combined":       // 汇总：只返回单站的统计信息与对应时间序列
                return_data = FloodResults.getSingleStationCombinedData(query_params);
                break;

        }
        return return_data;
    }

    public static void main(String[] args) {


        File dir = new File(System.getProperty("user.dir")+"/lib");
        if (dir.exists() && dir.isDirectory()) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File file : files) {

                    String name= file.getName();

                    String prefix=name.substring(0,name.lastIndexOf("."));

                    System.out.println("<dependency>\n" +
                            "            <groupId>com.nari</groupId>\n" +
                            "            <artifactId>"+prefix+"</artifactId>\n" +
                            "            <version>version</version>\n" +
                            "            <scope>system</scope>\n" +
                            "            <systemPath>${project.basedir}/lib/"+name+"</systemPath>\n" +
                            "        </dependency>");


                }
            }
        }


    }
}
