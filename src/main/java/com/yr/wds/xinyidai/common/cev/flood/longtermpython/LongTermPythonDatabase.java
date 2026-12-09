package com.yr.wds.xinyidai.common.cev.flood.longtermpython;

import com.nari.slsd.hps.dbmgr.conf.ServiceJDBC;
import com.nari.slsd.hps.dbmgr.conf.SqlManager;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/** Uses the existing named WDS/DM connection; this module never changes shared datasource settings. */
final class LongTermPythonDatabase {
    private LongTermPythonDatabase() { }

    static Connection connect(String serviceMark) throws SQLException {
        ServiceJDBC service = SqlManager.getSqlUserByService(serviceMark);
        if (service == null) throw new SQLException("数据库服务未配置: " + serviceMark);
        try { Class.forName(service.getDriver()); }
        catch (ClassNotFoundException ex) { throw new SQLException("数据库驱动不存在", ex); }
        return DriverManager.getConnection(service.getUrl(), service.getUser(), service.getPassword());
    }
}
