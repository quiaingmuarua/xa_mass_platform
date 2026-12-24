package com.xa.mass.worker.javase;

import java.sql.*;
import java.util.Map;
import java.util.Objects;

/** Package-local JDBC operations for the three XA LLM configuration owners. */
final class LlmRows {
    private LlmRows() {}

    @FunctionalInterface interface Reader { void accept(ResultSet row) throws SQLException; }
    @FunctionalInterface interface Change<T> { void apply(String id, T value) throws SQLException; }

    static void read(Connection c, String sql, Reader reader) throws SQLException {
        try (var statement = c.createStatement(); var rows = statement.executeQuery(sql)) {
            while (rows.next()) reader.accept(rows);
        }
    }

    static int update(Connection c, String sql, Object... values) throws SQLException {
        try (var statement = c.prepareStatement(sql)) {
            for (int i=0; i<values.length; i++) statement.setObject(i+1,values[i]);
            return statement.executeUpdate();
        }
    }

    static void revision(int count) throws SQLException {
        if (count != 1) throw new SQLException("XA LLM revision conflict");
    }

    static <T> void changed(Map<String,T> before, Map<String,T> after, Change<T> write) throws SQLException {
        for (var entry : after.entrySet())
            if (!Objects.equals(before.get(entry.getKey()), entry.getValue()))
                write.apply(entry.getKey(), entry.getValue());
    }
}
