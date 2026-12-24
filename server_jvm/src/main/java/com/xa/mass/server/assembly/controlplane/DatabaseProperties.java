package com.xa.mass.server.assembly.controlplane;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "xa.mass.database", ignoreUnknownFields = false)
public record DatabaseProperties(String url, String username, Path passwordFile, String deploymentId,
                                 @DefaultValue("12") int maximumPoolSize, String rootCertificate) {
    private static final Pattern URL = Pattern.compile("jdbc:postgresql://([a-zA-Z0-9.-]+)(?::[0-9]{1,5})?/[a-zA-Z0-9_-]+");

    public DatabaseProperties {
        if (rootCertificate != null && rootCertificate.isBlank()) rootCertificate = null;
        var address = URL.matcher(url == null ? "" : url);
        if (!address.matches() || username == null || username.isBlank() || passwordFile == null ||
                deploymentId == null || !deploymentId.matches("[a-zA-Z0-9_-]{1,100}") ||
                maximumPoolSize < 12 || maximumPoolSize > 64)
            throw new IllegalArgumentException("Configure xa.mass.database and initialize the deployment with xa-mass-db");
        if (!"127.0.0.1".equals(address.group(1)) && rootCertificate == null)
            throw new IllegalArgumentException("Remote PostgreSQL requires a trusted root certificate");
    }

    private Properties credentials() throws IOException {
        var properties = new Properties();
        properties.setProperty("user", username);
        var lines = Files.readAllLines(passwordFile);
        if (lines.size() != 1 || lines.getFirst().isEmpty()) throw new IOException("Expect one PostgreSQL password");
        properties.setProperty("password", lines.getFirst());
        properties.setProperty("sslmode", rootCertificate == null ? "disable" : "verify-full");
        if (rootCertificate != null) properties.setProperty("sslrootcert", rootCertificate);
        properties.setProperty("connectTimeout", "3");
        properties.setProperty("ApplicationName", "xa-mass");
        properties.setProperty("logServerErrorDetail", "false");
        properties.setProperty("options", "-c lock_timeout=2000 -c statement_timeout=15000 -c search_path=pg_catalog");
        return properties;
    }

    Connection exclusiveConnection() throws IOException, SQLException {
        var properties = credentials();
        properties.setProperty("socketTimeout", "3");
        return DriverManager.getConnection(url, properties);
    }

    HikariDataSource pool(boolean migrate) throws IOException {
        var config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setDataSourceProperties(credentials());
        config.addDataSourceProperty("socketTimeout", "20");
        config.setMaximumPoolSize(migrate ? 3 : maximumPoolSize);
        config.setMinimumIdle(1);
        config.setConnectionTimeout(3000);
        config.setValidationTimeout(1500);
        if (migrate) config.setConnectionInitSql("SET ROLE xa_mass_owner");
        return new HikariDataSource(config);
    }
}
