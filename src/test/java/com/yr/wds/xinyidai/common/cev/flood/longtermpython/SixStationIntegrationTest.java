package com.yr.wds.xinyidai.common.cev.flood.longtermpython;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;
import java.sql.*;
import java.time.YearMonth;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SixStationIntegrationTest {
    @Test void sixStationsThroughJavaAndPython() throws Exception {
        String endpoint=System.getProperty("longterm.six.pythonUrl");
        Assumptions.assumeTrue(endpoint!=null);
        String url="jdbc:h2:mem:six;DB_CLOSE_DELAY=-1";
        try(Connection db=DriverManager.getConnection(url);Statement p=db.createStatement()) {
            p.execute("CREATE TABLE WOU_DATA_MONTHDB(SENID VARCHAR(64),TIME TIMESTAMP,V DOUBLE)");
            p.execute("CREATE TABLE LTP_CLIMATE_FACTOR_MONTH(STATION_ID VARCHAR(64),FACTOR_MONTH DATE,B12 DOUBLE,B17 DOUBLE,B19 DOUBLE,B26 DOUBLE)");
        }
        String[] ids={"murong","changhai","ertan","deyu","baan","suwalong"};
        String[] features={"inflow,B19","inflow,B26","inflow,B12,B17,B26,B19","inflow","inflow","inflow"};
        List<LongTermPythonConfiguration.Station> stations=new ArrayList<>();
        for(int i=0;i<ids.length;i++) {
            LongTermPythonConfiguration.Station s=new LongTermPythonConfiguration.Station(ids[i],ids[i],ids[i],"",false,"TEST",features[i],0);
            s.monthTable="WOU_DATA_MONTHDB";stations.add(s);
        }
        LongTermPythonConfiguration config=new LongTermPythonConfiguration(){
            @Override public Settings load(){return new Settings(endpoint,stations,Collections.emptyMap(),Collections.emptyMap());}
        };
        LongTermPythonService service=new LongTermPythonService(config){
            @Override Connection connect(String database)throws SQLException{return DriverManager.getConnection(url);}
        };
        com.nari.slsd.hps.dbmgr.conf.ServiceJDBC jdbc=new com.nari.slsd.hps.dbmgr.conf.ServiceJDBC();
        jdbc.setService("TEST"); jdbc.setUrl(url);jdbc.setUser("");jdbc.setPassword("");jdbc.setDriver("org.h2.Driver");
        com.nari.slsd.hps.dbmgr.conf.SqlManager.setSqlServiceJDBCs(Collections.singletonList(jdbc));
        try(Connection db=DriverManager.getConnection(url);Statement p=db.createStatement()) {
            p.execute("CREATE TABLE LTP_FORECAST_RESULT(ID VARCHAR(36) PRIMARY KEY,STATION_ID VARCHAR(64),STATION_NAME VARCHAR(100),FORECAST_START DATE,TIME_TYPE VARCHAR(16),HORIZON_MONTHS INT,MODEL_DESC VARCHAR(200),FORECASTER VARCHAR(100),SAVED_AT TIMESTAMP,RESULT_JSON CLOB)");
        }
        LongTermPythonResultStore store=new LongTermPythonResultStore(config);
        for(int i=0;i<ids.length;i++) {
            String start=i<3?"2026-10":"2026-11";
            assertEquals(i<3?"2026-09":"2026-10",service.latestFeatureMonth(stations.get(i)));
            Map<String,Object> result=service.calculate(ids[i],start,12);
            List<Map> rows=(List<Map>)result.get("rows");assertEquals(12,rows.size());
            assertEquals(8,((List)result.get("factorRanking")).size());
            assertNotNull(result.get("dataQuality"));
            Map analog=(Map)result.get("analogProcesses");assertEquals(i<3,analog.get("enabled"));
            for(Map row:rows)assertTrue(((Number)row.get("forecastFlow")).doubleValue()>0);
            if(i>=3){assertNull(rows.get(0).get("informerForecast"));assertNull(rows.get(0).get("analogForecast"));}
            assertTrue(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(result).contains("modelType"));
            Map<String,Object> draft=store.draft(result);
            Map<String,Object> saved=store.save((String)draft.get("calculationId"),"SIX_TEST");
            Map<String,Object> detail=store.detail((String)saved.get("id"));
            assertEquals(12,((List)detail.get("rows")).size());
            assertEquals(result.get("modelType"),detail.get("modelType"));
            assertNotNull(detail.get("dataQuality"));
            if(i>=3)assertFalse(((String)detail.get("modelDesc")).contains("Informer"));
            java.nio.file.Path report=java.nio.file.Paths.get("output/model-review-20261201/java-results");
            java.nio.file.Files.createDirectories(report);
            new com.fasterxml.jackson.databind.ObjectMapper().writeValue(report.resolve(ids[i]+".json").toFile(),detail);
            assertEquals(1L,store.list(ids[i],null,null,null,null,null,1,20).get("total"));
            System.out.println("SIX_STATION_JAVA_HTTP_OK "+ids[i]);
        }
        // An inflow-only station must not touch a climate table, even if that table is absent.
        try(Connection db=DriverManager.getConnection(url);Statement p=db.createStatement()){p.execute("DROP TABLE LTP_CLIMATE_FACTOR_MONTH");}
        assertEquals(11,service.prepareInput(stations.get(3),YearMonth.of(2026,11)).rows.size());
        assertEquals("2026-10",service.latestFeatureMonth(stations.get(3)));
    }
}
