package io.floci.oci.services.nosql.driver;

import io.floci.oci.services.nosql.ddl.NosqlDdlParser;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.ColumnType;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.RecordField;
import io.floci.oci.services.nosql.model.StoredNosqlTable;
import io.floci.oci.services.nosql.model.StoredNosqlTable.Column;
import io.floci.oci.services.nosql.query.NosqlSyntaxException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts between NSON values and the row store's JSON-shaped values, which the REST API shares:
 * a TIMESTAMP is an ISO 8601 string and a BINARY a base64 string in the store, and their own NSON
 * types on the wire. Going out, each column's declared type picks the NSON type, so an INTEGER
 * column is always an NSON integer and a LONG one an NSON long, whatever number the store kept.
 */
final class DriverValues {

    private DriverValues() {
    }

    /** A decoded NSON value in the store's form. */
    static Object toStore(Object value) {
        return switch (value) {
            case null -> null;
            case Nson.Timestamp timestamp -> timestamp.iso();
            case byte[] bytes -> Base64.getEncoder().encodeToString(bytes);
            case Map<?, ?> map -> {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    out.put(String.valueOf(entry.getKey()), toStore(entry.getValue()));
                }
                yield out;
            }
            case List<?> list -> {
                List<Object> out = new ArrayList<>();
                for (Object item : list) {
                    out.add(toStore(item));
                }
                yield out;
            }
            default -> value;
        };
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> toStoreMap(Object value, String what) {
        if (!(value instanceof Map<?, ?>)) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, what + " must be a map");
        }
        return (Map<String, Object>) toStore(value);
    }

    /** A row or query result for the wire: fields named like a column take that column's NSON type. */
    static Map<String, Object> toWire(StoredNosqlTable table, Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            Column column = table == null ? null : table.column(entry.getKey());
            out.put(entry.getKey(), column == null ? untyped(entry.getValue(), false)
                    : typed(columnType(column), entry.getValue(), false));
        }
        return out;
    }

    /** A single column value, such as a generated identity, for the wire. */
    static Object toWire(Column column, Object value) {
        return typed(columnType(column), value, false);
    }

    private static ColumnType columnType(Column column) {
        try {
            return NosqlDdlParser.parseType(column.getType());
        } catch (NosqlSyntaxException e) {
            throw new IllegalStateException("Column " + column.getName() + " has an unreadable type "
                    + column.getType(), e);
        }
    }

    /** {@code nested} marks a value inside a JSON document, where null is JSON null. */
    private static Object typed(ColumnType type, Object value, boolean nested) {
        if (value == null) {
            return nested ? Nson.JSON_NULL : null;
        }
        return switch (type.base()) {
            case "INTEGER" -> value instanceof Number n ? (Object) n.intValue() : value;
            case "LONG" -> value instanceof Number n ? (Object) n.longValue() : value;
            case "FLOAT", "DOUBLE" -> value instanceof Number n ? (Object) n.doubleValue() : value;
            case "NUMBER" -> value instanceof Number n ? (Object) new BigDecimal(n.toString()) : value;
            case "TIMESTAMP" -> value instanceof String s ? new Nson.Timestamp(s) : value;
            case "BINARY" -> value instanceof String s ? binary(s) : value;
            case "JSON" -> untyped(value, true);
            case "ARRAY" -> {
                if (!(value instanceof List<?> list)) {
                    yield untyped(value, false);
                }
                boolean json = "JSON".equals(type.element().base());
                List<Object> out = new ArrayList<>();
                for (Object item : list) {
                    out.add(typed(type.element(), item, json));
                }
                yield out;
            }
            case "MAP" -> {
                if (!(value instanceof Map<?, ?> map)) {
                    yield untyped(value, false);
                }
                boolean json = "JSON".equals(type.element().base());
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    out.put(String.valueOf(entry.getKey()), typed(type.element(), entry.getValue(), json));
                }
                yield out;
            }
            case "RECORD" -> {
                if (!(value instanceof Map<?, ?> map)) {
                    yield untyped(value, false);
                }
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    String name = String.valueOf(entry.getKey());
                    ColumnType fieldType = type.fields().stream().filter(f -> f.name().equalsIgnoreCase(name))
                            .map(RecordField::type).findFirst().orElse(null);
                    out.put(name, fieldType == null ? untyped(entry.getValue(), false)
                            : typed(fieldType, entry.getValue(), false));
                }
                yield out;
            }
            default -> untyped(value, nested);
        };
    }

    private static Object untyped(Object value, boolean nested) {
        return switch (value) {
            case null -> nested ? Nson.JSON_NULL : null;
            case Map<?, ?> map -> {
                Map<String, Object> out = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    out.put(String.valueOf(entry.getKey()), untyped(entry.getValue(), nested));
                }
                yield out;
            }
            case List<?> list -> {
                List<Object> out = new ArrayList<>();
                for (Object item : list) {
                    out.add(untyped(item, nested));
                }
                yield out;
            }
            default -> value;
        };
    }

    private static Object binary(String base64) {
        try {
            return Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            return base64;
        }
    }
}
