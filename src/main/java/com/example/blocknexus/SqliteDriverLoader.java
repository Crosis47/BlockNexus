package com.example.blocknexus;

import java.sql.Driver;

final class SqliteDriverLoader {
    private static Driver driver;

    private SqliteDriverLoader() {}

    static synchronized Driver load() {
        if (driver == null) {
            driver = DeclaredJdbcDrivers.load("org.sqlite.JDBC",
                "org/xerial/sqlite-jdbc/3.46.0.1/sqlite-jdbc-3.46.0.1.jar",
                "354106661dfeaf7216458119e2be9cac46a1084327cc5eee0202916837006e1e");
        }
        return driver;
    }
}
