package io.ecochain.weaver.platform.infrastructure.persistence.run;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.ecochain.weaver.platform.infrastructure.json.RunInputJson;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.postgresql.util.PGobject;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Explicit Run input mapping, outside the globally scanned typehandler package. */
public final class RunInputTypeHandler extends BaseTypeHandler<JsonNode> {
    private static final ObjectReader JSON = RunInputJson.reader(new ObjectMapper());

    @Override
    public void setNonNullParameter(PreparedStatement statement, int index, JsonNode input, JdbcType type) throws SQLException {
        PGobject value = new PGobject();
        value.setType("jsonb");
        value.setValue(input.toString());
        statement.setObject(index, value);
    }

    @Override
    public JsonNode getNullableResult(ResultSet result, String column) throws SQLException { return parse(result.getString(column)); }
    @Override
    public JsonNode getNullableResult(ResultSet result, int column) throws SQLException { return parse(result.getString(column)); }
    @Override
    public JsonNode getNullableResult(CallableStatement result, int column) throws SQLException { return parse(result.getString(column)); }

    private JsonNode parse(String input) throws SQLException {
        if (input == null) return null;
        try { return JSON.readTree(input); }
        catch (JsonProcessingException invalid) { throw new SQLException("database contains invalid JSON", invalid); }
    }
}
