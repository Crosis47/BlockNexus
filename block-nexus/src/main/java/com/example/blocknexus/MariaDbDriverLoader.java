package com.example.blocknexus;

import java.sql.Driver;

final class MariaDbDriverLoader {
    private static Driver driver;

    private MariaDbDriverLoader() {}

    static synchronized Driver load() {
        if (driver == null) {
            driver = DeclaredJdbcDrivers.load("org.mariadb.jdbc.NonRegisteringDriver",
                "org/mariadb/jdbc/mariadb-java-client/4.0.0/mariadb-java-client-4.0.0.jar",
                "bb1211dac59ef4c54b7a8ad4755a913d36d2e81b34ca1d4cb9ffa9d5633df01f");
        }
        return driver;
    }
}
