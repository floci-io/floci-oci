package io.floci.oci.services.nosql.driver;

import io.floci.core.json.CoreJackson;
import io.floci.oci.core.common.OciException;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.nosql.NosqlService;
import io.floci.oci.services.nosql.NosqlService.WorkRequestOutcome;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.AlterTable;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.CreateIndex;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.CreateTable;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.DdlStatement;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.DropIndex;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.DropTable;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.IndexKeyDef;
import io.floci.oci.services.nosql.model.StoredNosqlTable;
import io.floci.oci.services.nosql.model.StoredNosqlTable.Column;
import io.floci.oci.services.nosql.model.StoredNosqlTable.Index;
import io.floci.oci.services.nosql.model.StoredNosqlTable.IndexKey;
import io.floci.oci.services.nosql.query.NosqlQueryParser;
import io.floci.oci.services.nosql.query.NosqlQueryParser.DeleteStatement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.InsertStatement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.SelectQuery;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Statement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.UpdateStatement;
import io.floci.oci.services.nosql.query.NosqlSyntaxException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Serves the Oracle NoSQL driver protocol (serial version 4, NSON) over the same table and row
 * store as the NoSQL REST API. A request body is a 2-byte big-endian serial version followed by an
 * NSON map of {@code h} (header: version, op code, table name, timeout) and {@code p} (payload); the
 * response is an NSON map whose {@code e} field is the error code, 0 on success. The layouts follow
 * nosql-java-sdk {@code ops/serde/nson/NsonSerializerFactory.java}.
 *
 * <p>Queries are always "simple" in the driver's sense: no {@code dq} driver plan is returned, so
 * the server evaluates the whole statement and the prepared form is opaque bytes the driver sends
 * back unchanged.
 */
@ApplicationScoped
public class NosqlDriverHandler {

    private static final Logger LOG = Logger.getLogger(NosqlDriverHandler.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final byte[] PREPARED_MAGIC = "floci-nosql-prepared/1\n".getBytes(StandardCharsets.UTF_8);

    private static final byte[] MULTI_DELETE_CONTINUATION =
            "floci-nosql-multidelete/1".getBytes(StandardCharsets.UTF_8);
    private static final int USAGE_PERIOD_SECONDS = 60;
    private static final int USAGE_PAGE_LIMIT = 1000;
    private static final int ISO_DATE_LENGTH = "uuuu-MM-dd".length();

    private final NosqlService service;
    private final CompartmentValidator compartments;
    private final Clock clock;

    @Inject
    public NosqlDriverHandler(NosqlService service, CompartmentValidator compartments, Clock clock) {
        this.service = service;
        this.compartments = compartments;
        this.clock = clock;
    }

    /** One request: {@code compartmentId} is the {@code x-nosql-compartment-id} header or the tenancy. */
    public byte[] handle(byte[] body, String compartmentId) {
        Nson.Reader reader = new Nson.Reader(body, 0);
        short serialVersion;
        try {
            serialVersion = reader.readShort();
        } catch (IllegalArgumentException e) {
            return error(DriverProtocol.BAD_PROTOCOL_MESSAGE, "The request has no serial version");
        }
        if (serialVersion != DriverProtocol.SERIAL_VERSION) {
            return unsupportedProtocol(serialVersion);
        }
        Map<String, Object> header;
        Map<String, Object> payload;
        try {
            Map<String, Object> request = asMap(reader.readValue(), "request");
            header = asMap(request.get(DriverProtocol.HEADER), DriverProtocol.HEADER);
            payload = request.get(DriverProtocol.PAYLOAD) == null ? Map.of()
                    : asMap(request.get(DriverProtocol.PAYLOAD), DriverProtocol.PAYLOAD);
        } catch (RuntimeException e) {
            return error(DriverProtocol.BAD_PROTOCOL_MESSAGE, "Malformed request: " + e.getMessage());
        }
        try {
            if (!compartments.isKnown(compartmentId)) {
                throw new DriverException(DriverProtocol.RESOURCE_NOT_FOUND, unknownCompartment(compartmentId));
            }
            int opCode = integer(header.get(DriverProtocol.OP_CODE), DriverProtocol.OP_CODE);
            String tableName = string(header.get(DriverProtocol.TABLE_NAME));
            return Nson.encode(dispatch(opCode, tableName, payload, compartmentId));
        } catch (DriverException e) {
            return error(e.errorCode(), e.getMessage());
        } catch (OciException e) {
            return error(DriverProtocol.ILLEGAL_ARGUMENT, e.getMessage());
        } catch (IllegalArgumentException e) {
            return error(DriverProtocol.BAD_PROTOCOL_MESSAGE, "Malformed request: " + e.getMessage());
        } catch (RuntimeException e) {
            LOG.warnv(e, "NoSQL driver request failed");
            return error(DriverProtocol.UNKNOWN_ERROR, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private Map<String, Object> dispatch(int opCode, String tableName, Map<String, Object> payload,
                                         String compartmentId) {
        return switch (opCode) {
            case DriverProtocol.OP_TABLE_REQUEST -> tableRequest(tableName, payload, compartmentId);
            case DriverProtocol.OP_GET_TABLE -> tableResult(requireTable(tableName, compartmentId),
                    DriverProtocol.STATE_ACTIVE, null);
            case DriverProtocol.OP_LIST_TABLES -> listTables(payload, compartmentId);
            case DriverProtocol.OP_GET_INDEXES -> getIndexes(tableName, payload, compartmentId);
            case DriverProtocol.OP_GET -> get(tableName, payload, compartmentId);
            case DriverProtocol.OP_PUT, DriverProtocol.OP_PUT_IF_ABSENT, DriverProtocol.OP_PUT_IF_PRESENT,
                 DriverProtocol.OP_PUT_IF_VERSION -> put(opCode, tableName, payload, compartmentId);
            case DriverProtocol.OP_DELETE, DriverProtocol.OP_DELETE_IF_VERSION ->
                    delete(tableName, payload, compartmentId);
            case DriverProtocol.OP_PREPARE -> prepare(payload, compartmentId);
            case DriverProtocol.OP_QUERY -> query(payload, compartmentId);
            case DriverProtocol.OP_WRITE_MULTIPLE -> writeMultiple(tableName, payload, compartmentId);
            case DriverProtocol.OP_MULTI_DELETE -> multiDelete(tableName, payload, compartmentId);
            case DriverProtocol.OP_GET_TABLE_USAGE -> tableUsage(tableName, payload, compartmentId);
            default -> throw new DriverException(DriverProtocol.OPERATION_NOT_SUPPORTED,
                    "Operation code " + opCode + " is not supported by floci-oci");
        };
    }

    // ── Tables ─────────────────────────────────────────────────────────────────

    private Map<String, Object> tableRequest(String headerTableName, Map<String, Object> payload,
                                             String compartmentId) {
        String statement = string(payload.get(DriverProtocol.STATEMENT));
        StoredNosqlTable.Limits limits = limits(payload.get(DriverProtocol.LIMITS));
        Map<String, String> freeformTags = tags(payload.get(DriverProtocol.FREE_FORM_TAGS),
                new TypeReference<Map<String, String>>() {});
        Map<String, Map<String, Object>> definedTags = tags(payload.get(DriverProtocol.DEFINED_TAGS),
                new TypeReference<Map<String, Map<String, Object>>>() {});
        String etag = string(payload.get(DriverProtocol.ETAG));
        if (statement == null || statement.isBlank()) {
            StoredNosqlTable table = requireTable(headerTableName, compartmentId);
            WorkRequestOutcome outcome = call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                    () -> service.updateTable(table.getId(), compartmentId, null, limits, freeformTags,
                            definedTags, etag));
            return tableResult(service.getTable(table.getId(), compartmentId), DriverProtocol.STATE_ACTIVE,
                    outcome.workRequestId());
        }
        DdlStatement ddl;
        try {
            ddl = NosqlDdlParser.parse(statement);
        } catch (NosqlSyntaxException e) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "Invalid DDL statement: " + e.getMessage());
        }
        return switch (ddl) {
            case CreateTable create -> {
                WorkRequestOutcome outcome;
                try (CompartmentValidator.Use ignored = useCompartment(compartmentId)) {
                    outcome = call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                            () -> service.createTable(create.tableName(), compartmentId, statement, limits, null,
                                    freeformTags, definedTags));
                }
                yield tableResult(service.getTable(outcome.tableId(), compartmentId), DriverProtocol.STATE_ACTIVE,
                        outcome.workRequestId());
            }
            case AlterTable alter -> {
                StoredNosqlTable table = requireTable(alter.tableName(), compartmentId);
                WorkRequestOutcome outcome = call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                        () -> service.updateTable(table.getId(), compartmentId, statement, limits, freeformTags,
                                definedTags, etag));
                yield tableResult(service.getTable(table.getId(), compartmentId), DriverProtocol.STATE_ACTIVE,
                        outcome.workRequestId());
            }
            case DropTable drop -> {
                Optional<StoredNosqlTable> table = findTable(drop.tableName(), compartmentId);
                WorkRequestOutcome outcome = call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                        () -> service.deleteTable(drop.tableName(), compartmentId, drop.ifExists(), etag));
                Map<String, Object> result = new LinkedHashMap<>();
                result.put(DriverProtocol.ERROR_CODE, 0);
                result.put(DriverProtocol.COMPARTMENT_OCID, compartmentId);
                table.ifPresent(t -> result.put(DriverProtocol.TABLE_OCID, t.getId()));
                result.put(DriverProtocol.TABLE_NAME, table.map(StoredNosqlTable::getName).orElse(drop.tableName()));
                result.put(DriverProtocol.TABLE_STATE, DriverProtocol.STATE_DROPPED);
                result.put(DriverProtocol.OPERATION_ID, outcome.workRequestId());
                yield result;
            }
            case CreateIndex create -> {
                StoredNosqlTable table = requireTable(create.tableName(), compartmentId);
                List<IndexKey> keys = new ArrayList<>();
                for (IndexKeyDef key : create.keys()) {
                    keys.add(new IndexKey(key.columnName(), key.jsonPath(), key.jsonFieldType()));
                }
                WorkRequestOutcome outcome = call(DriverProtocol.INDEX_NOT_FOUND, DriverProtocol.INDEX_EXISTS,
                        () -> service.createIndex(table.getId(), compartmentId, create.indexName(), keys,
                                create.ifNotExists()));
                yield tableResult(service.getTable(table.getId(), compartmentId), DriverProtocol.STATE_ACTIVE,
                        outcome.workRequestId());
            }
            case DropIndex drop -> {
                StoredNosqlTable table = requireTable(drop.tableName(), compartmentId);
                WorkRequestOutcome outcome = call(DriverProtocol.INDEX_NOT_FOUND, DriverProtocol.INDEX_EXISTS,
                        () -> service.deleteIndex(table.getId(), compartmentId, drop.indexName(), drop.ifExists(),
                                etag));
                yield tableResult(service.getTable(table.getId(), compartmentId), DriverProtocol.STATE_ACTIVE,
                        outcome.workRequestId());
            }
        };
    }

    private Map<String, Object> tableResult(StoredNosqlTable table, int state, String operationId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.COMPARTMENT_OCID, table.getCompartmentId());
        result.put(DriverProtocol.TABLE_OCID, table.getId());
        result.put(DriverProtocol.TABLE_NAME, table.getName());
        result.put(DriverProtocol.TABLE_STATE, state);
        StoredNosqlTable.Limits limits = table.getTableLimits();
        if (limits != null) {
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put(DriverProtocol.READ_UNITS, limits.getMaxReadUnits());
            lm.put(DriverProtocol.WRITE_UNITS, limits.getMaxWriteUnits());
            lm.put(DriverProtocol.STORAGE_GB, limits.getMaxStorageInGBs());
            lm.put(DriverProtocol.LIMITS_MODE, "ON_DEMAND".equals(limits.getCapacityMode())
                    ? DriverProtocol.ON_DEMAND : DriverProtocol.PROVISIONED);
            result.put(DriverProtocol.LIMITS, lm);
        }
        if (table.getDdlStatement() != null) {
            result.put(DriverProtocol.TABLE_DDL, table.getDdlStatement());
        }
        if (table.getEtag() != null) {
            result.put(DriverProtocol.ETAG, table.getEtag());
        }
        if (table.getFreeformTags() != null) {
            result.put(DriverProtocol.FREE_FORM_TAGS, json(table.getFreeformTags()));
        }
        if (table.getDefinedTags() != null) {
            result.put(DriverProtocol.DEFINED_TAGS, json(table.getDefinedTags()));
        }
        result.put(DriverProtocol.SCHEMA_FROZEN, "FROZEN".equals(table.getSchemaState()));
        if (operationId != null) {
            result.put(DriverProtocol.OPERATION_ID, operationId);
        }
        return result;
    }

    private Map<String, Object> listTables(Map<String, Object> payload, String compartmentId) {
        int start = Math.max(0, optionalInt(payload.get(DriverProtocol.LIST_START_INDEX)));
        int limit = Math.max(0, optionalInt(payload.get(DriverProtocol.LIST_MAX_TO_READ)));
        List<String> names = service.listTables(compartmentId, null, null, "name", "ASC").stream()
                .map(StoredNosqlTable::getName).toList();
        int from = Math.min(start, names.size());
        int to = limit == 0 ? names.size() : Math.min(names.size(), from + limit);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.TABLES, new ArrayList<Object>(names.subList(from, to)));
        result.put(DriverProtocol.LAST_INDEX, to);
        return result;
    }

    private Map<String, Object> getIndexes(String tableName, Map<String, Object> payload, String compartmentId) {
        StoredNosqlTable table = requireTable(tableName, compartmentId);
        String indexName = string(payload.get(DriverProtocol.INDEX));
        List<Index> indexes = table.getIndexes();
        if (indexName != null) {
            Index index = table.index(indexName);
            if (index == null) {
                throw new DriverException(DriverProtocol.INDEX_NOT_FOUND,
                        "Index " + indexName + " not found on table " + table.getName());
            }
            indexes = List.of(index);
        }
        List<Object> out = new ArrayList<>();
        for (Index index : indexes) {
            List<Object> fields = new ArrayList<>();
            for (IndexKey key : index.getKeys()) {
                Map<String, Object> field = new LinkedHashMap<>();
                field.put(DriverProtocol.PATH, key.getJsonPath() == null ? key.getColumnName()
                        : key.getColumnName() + "." + key.getJsonPath());
                if (key.getJsonFieldType() != null) {
                    field.put(DriverProtocol.TYPE, key.getJsonFieldType().toUpperCase(Locale.ROOT));
                }
                fields.add(field);
            }
            Map<String, Object> info = new LinkedHashMap<>();
            info.put(DriverProtocol.NAME, index.getName());
            info.put(DriverProtocol.FIELDS, fields);
            out.add(info);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.INDEXES, out);
        return result;
    }

    // ── Rows ───────────────────────────────────────────────────────────────────

    private Map<String, Object> get(String tableName, Map<String, Object> payload, String compartmentId) {
        StoredNosqlTable table = requireTable(tableName, compartmentId);
        Map<String, Object> key = DriverValues.toStoreMap(payload.get(DriverProtocol.KEY), "key");
        Optional<NosqlService.RowRead> row = call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                () -> service.getRowByKey(table.getId(), compartmentId, key));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.CONSUMED, consumed(1, 0));
        row.ifPresent(r -> {
            Map<String, Object> out = new LinkedHashMap<>();
            Long modified = epochMillis(r.timeModified());
            if (modified != null) {
                out.put(DriverProtocol.MODIFIED, modified);
            }
            if (r.expiresAt() != null) {
                out.put(DriverProtocol.EXPIRATION, r.expiresAt());
            }
            out.put(DriverProtocol.ROW_VERSION, versionBytes(r.version()));
            out.put(DriverProtocol.VALUE, DriverValues.toWire(table, r.value()));
            result.put(DriverProtocol.ROW, out);
        });
        return result;
    }

    private Map<String, Object> put(int opCode, String tableName, Map<String, Object> payload,
                                    String compartmentId) {
        StoredNosqlTable table = requireTable(tableName, compartmentId);
        Map<String, Object> value = DriverValues.toStoreMap(payload.get(DriverProtocol.VALUE), "value");
        String option = putOption(opCode);
        String matchVersion = null;
        if (opCode == DriverProtocol.OP_PUT_IF_VERSION) {
            matchVersion = matchVersion(payload);
        }
        Duration ttl = ttl(string(payload.get(DriverProtocol.TTL)));
        boolean useTableDefault = ttl == null && bool(payload.get(DriverProtocol.UPDATE_TTL));
        String ifMatch = matchVersion;
        NosqlService.PutOutcome outcome = call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                () -> service.putRowWithTtl(table.getId(), compartmentId, value, option,
                        bool(payload.get(DriverProtocol.RETURN_ROW)), ttl, useTableDefault,
                        bool(payload.get(DriverProtocol.EXACT_MATCH)), ifMatch));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.CONSUMED, consumed(outcome.version() == null ? 1 : 0,
                outcome.version() == null ? 0 : 1));
        if (outcome.version() != null) {
            result.put(DriverProtocol.ROW_VERSION, versionBytes(outcome.version()));
        }
        Map<String, Object> returnInfo = returnInfo(table, outcome.existingVersion(), outcome.existingValue());
        if (returnInfo != null) {
            result.put(DriverProtocol.RETURN_INFO, returnInfo);
        }
        if (outcome.generatedValue() != null) {
            result.put(DriverProtocol.GENERATED, generated(table, outcome.generatedValue()));
        }
        return result;
    }

    private Map<String, Object> delete(String tableName, Map<String, Object> payload, String compartmentId) {
        StoredNosqlTable table = requireTable(tableName, compartmentId);
        Map<String, Object> key = DriverValues.toStoreMap(payload.get(DriverProtocol.KEY), "key");
        String ifMatch = payload.get(DriverProtocol.ROW_VERSION) == null ? null : matchVersion(payload);
        NosqlService.DeleteOutcome outcome = call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                () -> service.deleteRowByKey(table.getId(), compartmentId, key,
                        bool(payload.get(DriverProtocol.RETURN_ROW)), ifMatch));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.CONSUMED, consumed(1, outcome.success() ? 1 : 0));
        result.put(DriverProtocol.SUCCESS, outcome.success());
        Map<String, Object> returnInfo = returnInfo(table, outcome.existingVersion(), outcome.existingValue());
        if (returnInfo != null) {
            result.put(DriverProtocol.RETURN_INFO, returnInfo);
        }
        return result;
    }

    // ── WriteMultiple, MultiDelete ─────────────────────────────────────────────

    /**
     * WriteMultiple: the operations array {@code os}, each a put or delete map led by its op code,
     * with {@code a} abortIfUnsuccessful. The table name is in the header when every operation
     * uses the same table, otherwise in each operation.
     */
    private Map<String, Object> writeMultiple(String headerTableName, Map<String, Object> payload,
                                              String compartmentId) {
        if (!(payload.get(DriverProtocol.OPERATIONS) instanceof List<?> operations) || operations.isEmpty()) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "The WriteMultiple request has no operations");
        }
        if (operations.size() > DriverProtocol.BATCH_OP_NUMBER_LIMIT) {
            throw new DriverException(DriverProtocol.BATCH_OP_NUMBER_LIMIT_EXCEEDED,
                    "The WriteMultiple request has " + operations.size() + " operations, more than the limit of "
                            + DriverProtocol.BATCH_OP_NUMBER_LIMIT);
        }
        String tableName = headerTableName;
        List<NosqlService.WriteOp> ops = new ArrayList<>();
        for (Object item : operations) {
            Map<String, Object> op = asMap(item, DriverProtocol.OPERATIONS);
            String opTable = string(op.get(DriverProtocol.TABLE_NAME));
            if (opTable != null) {
                if (tableName == null) {
                    tableName = opTable;
                } else if (!tableName.equalsIgnoreCase(opTable)) {
                    throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "All operations of a WriteMultiple"
                            + " request must be on one table, got " + tableName + " and " + opTable
                            + " (floci-oci has no child tables)");
                }
            }
            ops.add(writeOp(op));
        }
        StoredNosqlTable table = requireTable(tableName, compartmentId);
        NosqlService.WriteMultipleOutcome outcome = call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                () -> service.writeMultiple(table.getId(), compartmentId, ops));
        int written = outcome.success()
                ? (int) outcome.results().stream().filter(NosqlService.OpOutcome::success).count() : 0;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.CONSUMED, consumed(ops.size(), written));
        if (outcome.success()) {
            List<Object> results = new ArrayList<>();
            for (NosqlService.OpOutcome opOutcome : outcome.results()) {
                results.add(operationResult(table, opOutcome));
            }
            result.put(DriverProtocol.WM_SUCCESS, results);
        } else {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put(DriverProtocol.WM_FAIL_INDEX, outcome.failedIndex());
            failure.put(DriverProtocol.WM_FAIL_RESULT, operationResult(table, outcome.results().getFirst()));
            result.put(DriverProtocol.WM_FAILURE, failure);
        }
        return result;
    }

    private static NosqlService.WriteOp writeOp(Map<String, Object> op) {
        if (!(op.get(DriverProtocol.OP_CODE) instanceof Number code)) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "A WriteMultiple operation has no op code");
        }
        boolean returnRow = bool(op.get(DriverProtocol.RETURN_ROW));
        boolean abort = bool(op.get(DriverProtocol.ABORT_ON_FAIL));
        return switch (code.intValue()) {
            case DriverProtocol.OP_PUT, DriverProtocol.OP_PUT_IF_ABSENT, DriverProtocol.OP_PUT_IF_PRESENT,
                 DriverProtocol.OP_PUT_IF_VERSION -> {
                Duration ttl = ttl(string(op.get(DriverProtocol.TTL)));
                yield new NosqlService.PutOp(DriverValues.toStoreMap(op.get(DriverProtocol.VALUE), "value"),
                        putOption(code.intValue()), ttl, ttl == null && bool(op.get(DriverProtocol.UPDATE_TTL)),
                        bool(op.get(DriverProtocol.EXACT_MATCH)),
                        code.intValue() == DriverProtocol.OP_PUT_IF_VERSION ? matchVersion(op) : null,
                        returnRow, abort);
            }
            case DriverProtocol.OP_DELETE, DriverProtocol.OP_DELETE_IF_VERSION ->
                    new NosqlService.DeleteOp(DriverValues.toStoreMap(op.get(DriverProtocol.KEY), "key"),
                            code.intValue() == DriverProtocol.OP_DELETE_IF_VERSION ? matchVersion(op) : null,
                            returnRow, abort);
            default -> throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT,
                    "Operation code " + code + " is not a put or delete and cannot be part of a WriteMultiple");
        };
    }

    private static String putOption(int opCode) {
        return switch (opCode) {
            case DriverProtocol.OP_PUT_IF_ABSENT -> "IF_ABSENT";
            case DriverProtocol.OP_PUT_IF_PRESENT -> "IF_PRESENT";
            default -> null;
        };
    }

    private static Map<String, Object> operationResult(StoredNosqlTable table, NosqlService.OpOutcome outcome) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.SUCCESS, outcome.success());
        if (outcome.version() != null) {
            result.put(DriverProtocol.ROW_VERSION, versionBytes(outcome.version()));
        }
        Map<String, Object> returnInfo = returnInfo(table, outcome.existingVersion(), outcome.existingValue());
        if (returnInfo != null) {
            result.put(DriverProtocol.RETURN_INFO, returnInfo);
        }
        if (outcome.generatedValue() != null) {
            result.put(DriverProtocol.GENERATED, generated(table, outcome.generatedValue()));
        }
        return result;
    }

    /**
     * MultiDelete: the partial key {@code k}, an optional range {@code rg} on the next primary key
     * column, and {@code mw} maxWriteKB. Each deleted row counts as one write kilobyte; when the
     * limit stops the delete, the result carries a continuation key and the driver sends the
     * request again with it, which deletes the rows still matching.
     */
    private Map<String, Object> multiDelete(String tableName, Map<String, Object> payload, String compartmentId) {
        StoredNosqlTable table = requireTable(tableName, compartmentId);
        Map<String, Object> key = DriverValues.toStoreMap(payload.get(DriverProtocol.KEY), "key");
        NosqlService.KeyRange range = keyRange(payload.get(DriverProtocol.RANGE));
        int maxWriteKB = optionalInt(payload.get(DriverProtocol.MAX_WRITE_KB));
        if (maxWriteKB < 0) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "maxWriteKB must be >= 0, got " + maxWriteKB);
        }
        Object continuation = payload.get(DriverProtocol.CONTINUATION_KEY);
        if (continuation != null && !(continuation instanceof byte[] bytes
                && Arrays.equals(bytes, MULTI_DELETE_CONTINUATION))) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "Invalid continuation key");
        }
        int maxRows = maxWriteKB == 0 ? DriverProtocol.WRITE_KB_LIMIT
                : Math.min(maxWriteKB, DriverProtocol.WRITE_KB_LIMIT);
        NosqlService.MultiDeleteOutcome outcome = call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                () -> service.multiDelete(table.getId(), compartmentId, key, range, maxRows));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.CONSUMED, consumed(outcome.deleted(), outcome.deleted()));
        result.put(DriverProtocol.NUM_DELETIONS, outcome.deleted());
        if (outcome.more()) {
            result.put(DriverProtocol.CONTINUATION_KEY, MULTI_DELETE_CONTINUATION.clone());
        }
        return result;
    }

    private static NosqlService.KeyRange keyRange(Object value) {
        if (value == null) {
            return null;
        }
        Map<String, Object> range = asMap(value, DriverProtocol.RANGE);
        Map<String, Object> start = range.get(DriverProtocol.START) == null ? null
                : asMap(range.get(DriverProtocol.START), DriverProtocol.START);
        Map<String, Object> end = range.get(DriverProtocol.END) == null ? null
                : asMap(range.get(DriverProtocol.END), DriverProtocol.END);
        return new NosqlService.KeyRange(requireString(range.get(DriverProtocol.RANGE_PATH), "range path"),
                start == null ? null : DriverValues.toStore(start.get(DriverProtocol.VALUE)),
                start != null && bool(start.get(DriverProtocol.INCLUSIVE)),
                end == null ? null : DriverValues.toStore(end.get(DriverProtocol.VALUE)),
                end != null && bool(end.get(DriverProtocol.INCLUSIVE)));
    }

    // ── Table usage ────────────────────────────────────────────────────────────

    /**
     * GetTableUsage: one record per completed minute in [{@code sr}, {@code en}), or the latest
     * completed minute when no range is given, paged by {@code ls} start index and {@code lx}
     * limit. Nothing is metered, so every count is zero.
     */
    private Map<String, Object> tableUsage(String tableName, Map<String, Object> payload, String compartmentId) {
        StoredNosqlTable table = requireTable(tableName, compartmentId);
        Instant start = usageTime(payload.get(DriverProtocol.START), "start");
        Instant end = usageTime(payload.get(DriverProtocol.END), "end");
        int limit = optionalInt(payload.get(DriverProtocol.LIST_MAX_TO_READ));
        int startIndex = optionalInt(payload.get(DriverProtocol.LIST_START_INDEX));
        if (limit < 0 || startIndex < 0) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "limit and startIndex must be >= 0");
        }
        if (start != null && end != null && start.isAfter(end)) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT,
                    "The usage start time " + start + " is after the end time " + end);
        }
        long period = USAGE_PERIOD_SECONDS;
        long completed = Math.floorDiv(clock.instant().getEpochSecond(), period) * period;
        long to = end == null ? completed
                : Math.min(completed, Math.floorDiv(end.getEpochSecond(), period) * period);
        long from = start == null ? to - period : Math.floorDiv(start.getEpochSecond(), period) * period;
        long available = Math.max(0, (to - from) / period);
        int pageSize = limit == 0 ? USAGE_PAGE_LIMIT : Math.min(limit, USAGE_PAGE_LIMIT);
        long first = Math.min(startIndex, available);
        long last = Math.min(available, first + pageSize);
        List<Object> records = new ArrayList<>();
        for (long index = first; index < last; index++) {
            Map<String, Object> usage = new LinkedHashMap<>();
            usage.put(DriverProtocol.START, Instant.ofEpochSecond(from + index * period).toString());
            usage.put(DriverProtocol.TABLE_USAGE_PERIOD, USAGE_PERIOD_SECONDS);
            usage.put(DriverProtocol.READ_UNITS, 0);
            usage.put(DriverProtocol.WRITE_UNITS, 0);
            usage.put(DriverProtocol.STORAGE_GB, 0);
            usage.put(DriverProtocol.READ_THROTTLE_COUNT, 0);
            usage.put(DriverProtocol.WRITE_THROTTLE_COUNT, 0);
            usage.put(DriverProtocol.STORAGE_THROTTLE_COUNT, 0);
            usage.put(DriverProtocol.MAX_SHARD_USAGE_PERCENT, 0);
            records.add(usage);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.TABLE_NAME, table.getName());
        result.put(DriverProtocol.TABLE_USAGE, records);
        result.put(DriverProtocol.LAST_INDEX, (int) last);
        return result;
    }

    /** A usage bound as the driver writes it: ISO 8601, UTC unless it carries an offset. */
    static Instant usageTime(Object value, String what) {
        String text = string(value);
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            if (text.length() == ISO_DATE_LENGTH) {
                return LocalDate.parse(text).atStartOfDay(ZoneOffset.UTC).toInstant();
            }
            TemporalAccessor parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(text, OffsetDateTime::from,
                    LocalDateTime::from);
            return parsed instanceof OffsetDateTime offset ? offset.toInstant()
                    : ((LocalDateTime) parsed).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "Invalid usage " + what + " time: " + text);
        }
    }

    private static Map<String, Object> returnInfo(StoredNosqlTable table, String existingVersion,
                                                  Map<String, Object> existingValue) {
        if (existingVersion == null && existingValue == null) {
            return null;
        }
        Map<String, Object> info = new LinkedHashMap<>();
        if (existingValue != null) {
            info.put(DriverProtocol.EXISTING_VALUE, DriverValues.toWire(table, existingValue));
        }
        if (existingVersion != null) {
            info.put(DriverProtocol.EXISTING_VERSION, versionBytes(existingVersion));
        }
        return info;
    }

    private static Object generated(StoredNosqlTable table, String generatedValue) {
        StoredNosqlTable.Identity identity = table.getIdentity();
        if (identity != null) {
            Column column = table.column(identity.getColumnName());
            try {
                return DriverValues.toWire(column, Long.parseLong(generatedValue));
            } catch (NumberFormatException notIdentity) {
                LOG.tracev("Generated value {0} is not an identity value: {1}", generatedValue,
                        notIdentity.getMessage());
            }
        }
        return generatedValue;
    }

    // ── Queries ────────────────────────────────────────────────────────────────

    private Map<String, Object> prepare(Map<String, Object> payload, String compartmentId) {
        String statement = requireString(payload.get(DriverProtocol.STATEMENT), "statement");
        Statement parsed = parseQuery(statement);
        call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                () -> service.prepare(compartmentId, statement));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.CONSUMED, consumed(0, 0));
        putPrepared(result, statement, parsed);
        return result;
    }

    private Map<String, Object> query(Map<String, Object> payload, String compartmentId) {
        boolean prepared = bool(payload.get(DriverProtocol.IS_PREPARED));
        String statement = prepared ? decodePrepared(payload.get(DriverProtocol.PREPARED_QUERY))
                : requireString(payload.get(DriverProtocol.STATEMENT), "statement");
        Statement parsed = parseQuery(statement);
        Map<String, Object> variables = new LinkedHashMap<>();
        if (payload.get(DriverProtocol.BIND_VARIABLES) instanceof List<?> bound) {
            for (Object item : bound) {
                Map<String, Object> variable = asMap(item, DriverProtocol.BIND_VARIABLES);
                variables.put(requireString(variable.get(DriverProtocol.NAME), "variable name"),
                        DriverValues.toStore(variable.get(DriverProtocol.VALUE)));
            }
        }
        NosqlService.QueryOutcome outcome = call(DriverProtocol.TABLE_NOT_FOUND, DriverProtocol.TABLE_EXISTS,
                () -> service.query(compartmentId, statement, false, variables,
                        payload.get(DriverProtocol.CONTINUATION_KEY) != null));
        StoredNosqlTable table = requireTable(parsed.tableName(), compartmentId);
        int offset = continuationOffset(payload.get(DriverProtocol.CONTINUATION_KEY));
        int limit = outcome.pageable() ? Math.max(0, optionalInt(payload.get(DriverProtocol.NUMBER_LIMIT))) : 0;
        List<Map<String, Object>> items = outcome.items();
        int from = Math.min(offset, items.size());
        int to = limit == 0 ? items.size() : Math.min(items.size(), from + limit);
        List<Object> results = new ArrayList<>();
        for (Map<String, Object> item : items.subList(from, to)) {
            results.add(parsed.projection() == null ? item
                    : DriverValues.toWire(table, parsed.projection(), item));
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(DriverProtocol.ERROR_CODE, 0);
        result.put(DriverProtocol.CONSUMED, consumed(from == 0 ? outcome.rowsRead() : 0,
                outcome.rowsWritten()));
        result.put(DriverProtocol.QUERY_RESULTS, results);
        if (to < items.size()) {
            result.put(DriverProtocol.CONTINUATION_KEY, ByteBuffer.allocate(Integer.BYTES).putInt(to).array());
        }
        result.put(DriverProtocol.REACHED_LIMIT, false);
        if (!prepared) {
            putPrepared(result, statement, parsed);
        }
        return result;
    }

    private static void putPrepared(Map<String, Object> result, String statement, Statement parsed) {
        ByteArrayOutputStream prepared = new ByteArrayOutputStream();
        prepared.writeBytes(PREPARED_MAGIC);
        prepared.writeBytes(statement.getBytes(StandardCharsets.UTF_8));
        result.put(DriverProtocol.PREPARED_QUERY, prepared.toByteArray());
        result.put(DriverProtocol.TABLE_NAME, parsed.tableName());
        result.put(DriverProtocol.QUERY_OPERATION, switch (parsed) {
            case SelectQuery ignored -> DriverProtocol.QUERY_OPERATION_SELECT;
            case InsertStatement ignored -> DriverProtocol.QUERY_OPERATION_INSERT;
            case UpdateStatement ignored -> DriverProtocol.QUERY_OPERATION_UPDATE;
            case DeleteStatement ignored -> DriverProtocol.QUERY_OPERATION_DELETE;
        });
    }

    private static String decodePrepared(Object value) {
        if (!(value instanceof byte[] bytes) || bytes.length < PREPARED_MAGIC.length
                || !Arrays.equals(bytes, 0, PREPARED_MAGIC.length, PREPARED_MAGIC, 0, PREPARED_MAGIC.length)) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT,
                    "The prepared query was not prepared by this server");
        }
        return new String(bytes, PREPARED_MAGIC.length, bytes.length - PREPARED_MAGIC.length, StandardCharsets.UTF_8);
    }

    private static int continuationOffset(Object value) {
        if (value == null) {
            return 0;
        }
        if (!(value instanceof byte[] bytes) || bytes.length != Integer.BYTES) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "Invalid continuation key");
        }
        return Math.max(0, ByteBuffer.wrap(bytes).getInt());
    }

    private static Statement parseQuery(String statement) {
        try {
            return NosqlQueryParser.parseStatement(statement);
        } catch (NosqlSyntaxException e) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "Invalid query statement: " + e.getMessage());
        }
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    /**
     * Holds the compartment against deletion while a table is created in it, as the REST
     * CreateTable does with {@link CompartmentValidator#useInBody}.
     */
    private CompartmentValidator.Use useCompartment(String compartmentId) {
        try {
            return compartments.useInBody(compartmentId);
        } catch (OciException e) {
            if (!"RelatedResourceNotAuthorizedOrNotFound".equals(e.getCode())) {
                throw e;
            }
            throw new DriverException(DriverProtocol.RESOURCE_NOT_FOUND, unknownCompartment(compartmentId), e);
        }
    }

    private static String unknownCompartment(String compartmentId) {
        return "Authorization failed or requested resource not found: compartment " + compartmentId;
    }

    private StoredNosqlTable requireTable(String tableName, String compartmentId) {
        if (tableName == null || tableName.isBlank()) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "The request has no table name");
        }
        return findTable(tableName, compartmentId).orElseThrow(() -> new DriverException(
                DriverProtocol.TABLE_NOT_FOUND, "Table not found: " + tableName));
    }

    private Optional<StoredNosqlTable> findTable(String tableName, String compartmentId) {
        try {
            StoredNosqlTable table = service.getTable(tableName, compartmentId);
            return "DELETED".equals(table.getLifecycleState()) ? Optional.empty() : Optional.of(table);
        } catch (OciException e) {
            if (e.getHttpStatus() == 404) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * Runs a service call and maps its {@link OciException}: 404 to {@code notFound}, 409 to
     * {@code exists}, 412 to ETAG_MISMATCH and any other client error to ILLEGAL_ARGUMENT.
     */
    private static <T> T call(int notFound, int exists, ServiceCall<T> call) {
        try {
            return call.run();
        } catch (OciException e) {
            int code = switch (e.getHttpStatus()) {
                case 404 -> notFound;
                case 409 -> exists;
                case 412 -> DriverProtocol.ETAG_MISMATCH;
                default -> e.getHttpStatus() < 500 ? DriverProtocol.ILLEGAL_ARGUMENT : DriverProtocol.UNKNOWN_ERROR;
            };
            throw new DriverException(code, e.getMessage(), e);
        }
    }

    @FunctionalInterface
    private interface ServiceCall<T> {
        T run();
    }

    private static Map<String, Object> consumed(int read, int write) {
        Map<String, Object> consumed = new LinkedHashMap<>();
        consumed.put(DriverProtocol.READ_UNITS, read);
        consumed.put(DriverProtocol.READ_KB, read);
        consumed.put(DriverProtocol.WRITE_KB, write);
        return consumed;
    }

    private static StoredNosqlTable.Limits limits(Object value) {
        if (value == null) {
            return null;
        }
        Map<String, Object> map = asMap(value, DriverProtocol.LIMITS);
        int mode = optionalInt(map.get(DriverProtocol.LIMITS_MODE));
        return new StoredNosqlTable.Limits(optionalInt(map.get(DriverProtocol.READ_UNITS)),
                optionalInt(map.get(DriverProtocol.WRITE_UNITS)), optionalInt(map.get(DriverProtocol.STORAGE_GB)),
                mode == DriverProtocol.ON_DEMAND ? "ON_DEMAND" : "PROVISIONED");
    }

    private static <T> T tags(Object value, TypeReference<T> type) {
        String text = string(value);
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(text, type);
        } catch (JacksonException e) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "Invalid tags: " + e.getOriginalMessage());
        }
    }

    private static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot encode tags", e);
        }
    }

    /** A TTL as the driver writes it, {@code TimeToLive.toString()}: a count and HOURS or DAYS. */
    static Duration ttl(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String[] parts = text.trim().split("\\s+");
        try {
            long value = Long.parseLong(parts[0]);
            if (parts.length != 2 || value < 0) {
                throw new NumberFormatException(text);
            }
            return switch (parts[1].toUpperCase(Locale.ROOT)) {
                case "DAYS" -> Duration.ofDays(value);
                case "HOURS" -> Duration.ofHours(value);
                default -> throw new NumberFormatException(text);
            };
        } catch (NumberFormatException e) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "Invalid TTL: " + text);
        }
    }

    private static String matchVersion(Map<String, Object> payload) {
        if (!(payload.get(DriverProtocol.ROW_VERSION) instanceof byte[] version)) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "The request has no match version");
        }
        return Base64.getEncoder().encodeToString(version);
    }

    private static byte[] versionBytes(String version) {
        try {
            return Base64.getDecoder().decode(version);
        } catch (IllegalArgumentException e) {
            return version.getBytes(StandardCharsets.UTF_8);
        }
    }

    private static Long epochMillis(String iso) {
        if (iso == null) {
            return null;
        }
        try {
            return Instant.parse(iso).toEpochMilli();
        } catch (DateTimeParseException e) {
            LOG.tracev("Row modification time {0} is not an instant: {1}", iso, e.getMessage());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value, String what) {
        if (!(value instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(what + " is not a map");
        }
        return (Map<String, Object>) value;
    }

    private static String string(Object value) {
        return value instanceof String s ? s : null;
    }

    private static String requireString(Object value, String what) {
        String s = string(value);
        if (s == null || s.isBlank()) {
            throw new DriverException(DriverProtocol.ILLEGAL_ARGUMENT, "The request has no " + what);
        }
        return s;
    }

    private static int integer(Object value, String what) {
        if (!(value instanceof Number n)) {
            throw new DriverException(DriverProtocol.BAD_PROTOCOL_MESSAGE, "The request header has no " + what);
        }
        return n.intValue();
    }

    private static int optionalInt(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    private static boolean bool(Object value) {
        return Boolean.TRUE.equals(value);
    }

    static byte[] error(int code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put(DriverProtocol.ERROR_CODE, code);
        error.put(DriverProtocol.EXCEPTION, message == null ? "" : message);
        return Nson.encode(error);
    }

    /**
     * A serial version other than 4 is answered the way a pre-V4 server answers V4: the single
     * error byte UNSUPPORTED_PROTOCOL and a message string, which the driver turns into
     * UnsupportedProtocolException (NsonSerializerFactory {@code getMapWalker}) and so retries with
     * the next lower version until it gives up.
     */
    private static byte[] unsupportedProtocol(short serialVersion) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(DriverProtocol.UNSUPPORTED_PROTOCOL);
        byte[] message = ("Invalid driver serial version " + serialVersion + ": floci-oci serves version "
                + DriverProtocol.SERIAL_VERSION).getBytes(StandardCharsets.UTF_8);
        Nson.writePackedLong(out, message.length);
        out.writeBytes(message);
        return out.toByteArray();
    }
}
