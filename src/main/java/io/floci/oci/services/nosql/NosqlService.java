package io.floci.oci.services.nosql;

import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.StorageFactory;
import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.core.common.CompartmentUsage;
import io.floci.oci.core.common.Etags;
import io.floci.oci.core.common.OciContext;
import io.floci.oci.core.common.OciEvents;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Ocids;
import io.floci.oci.core.common.ServiceDescriptor;
import io.floci.oci.core.common.ServiceRegistry;
import io.floci.oci.core.common.Timestamps;
import io.floci.oci.core.storage.TenancyAwareStorageBackend;
import io.floci.oci.core.workrequest.StoredWorkRequest;
import io.floci.oci.core.workrequest.WorkRequestService;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.AlterTable;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.ColumnDef;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.ColumnType;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.CreateIndex;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.CreateTable;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.DdlStatement;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.DropIndex;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.DropTable;
import io.floci.oci.services.nosql.ddl.NosqlDdlParser.RecordField;
import io.floci.oci.services.nosql.driver.NosqlDriverController;
import io.floci.oci.services.nosql.model.StoredNosqlRow;
import io.floci.oci.services.nosql.model.StoredNosqlTable;
import io.floci.oci.services.nosql.model.StoredNosqlTable.Column;
import io.floci.oci.services.nosql.model.StoredNosqlTable.Index;
import io.floci.oci.services.nosql.model.StoredNosqlTable.IndexKey;
import io.floci.oci.services.nosql.query.NosqlQueryEvaluator;
import io.floci.oci.services.nosql.query.NosqlQueryEvaluator.PathTypes;
import io.floci.oci.services.nosql.query.NosqlQueryParser;
import io.floci.oci.services.nosql.query.NosqlQueryParser.DeleteStatement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Expr;
import io.floci.oci.services.nosql.query.NosqlQueryParser.InsertStatement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.SelectQuery;
import io.floci.oci.services.nosql.query.NosqlQueryParser.SetClause;
import io.floci.oci.services.nosql.query.NosqlQueryParser.Statement;
import io.floci.oci.services.nosql.query.NosqlQueryParser.UpdateStatement;
import io.floci.oci.services.nosql.query.NosqlSyntaxException;
import io.floci.oci.services.nosql.query.NosqlTimestamps;
import io.floci.oci.services.nosql.query.NosqlTokenizer.Token;
import io.floci.oci.services.nosql.query.NosqlTokens;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * NoSQL Database Cloud Service, API {@code 20190828}: tables created from DDL, their indexes,
 * single-row puts, gets and deletes, and a subset of SQL over the rows: SELECT, INSERT, UPSERT,
 * UPDATE and DELETE. Every table mutation
 * completes synchronously and records a SUCCEEDED work request whose resource is
 * {@code TABLE}/{@code CREATED|UPDATED|DELETED}/the table OCID, which is what Terraform waits on.
 * Index changes are table updates on the wire: the work request operation enum has no index
 * operation.
 */
@ApplicationScoped
public class NosqlService implements CompartmentUsage, Resettable {

    private static final Logger LOG = Logger.getLogger(NosqlService.class);

    static final String WR_SERVICE = "nosql";
    static final String API = "/20190828";
    static final String ENTITY_TABLE = "TABLE";
    private static final int ON_DEMAND_STORAGE_GB = 25;
    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,255}");
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

    private final StorageBackend<String, StoredNosqlTable> tables;
    private final StorageBackend<String, StoredNosqlRow> rows;
    private final EmulatorConfig config;
    private final OciContext ociContext;
    private final ServiceRegistry serviceRegistry;
    private final WorkRequestService workRequests;
    private final Clock clock;
    private final NosqlEvents events;

    @Inject
    public NosqlService(StorageFactory storageFactory, EmulatorConfig config, ServiceRegistry serviceRegistry,
                        WorkRequestService workRequests, OciContext ociContext, Clock clock,
                        Instance<OciEvents> events) {
        this.events = new NosqlEvents(OciEvents.of(events));
        this.config = config;
        this.serviceRegistry = serviceRegistry;
        this.workRequests = workRequests;
        this.ociContext = ociContext;
        this.clock = clock;
        this.tables = storageFactory.create("nosql", "nosql-tables.json",
                new TypeReference<Map<String, StoredNosqlTable>>() {});
        this.rows = storageFactory.create("nosql", "nosql-rows.json",
                new TypeReference<Map<String, StoredNosqlRow>>() {});
        storageFactory.afterLoad(this::rekeyTimestampRows);
    }

    NosqlService(StorageBackend<String, StoredNosqlTable> tables, StorageBackend<String, StoredNosqlRow> rows,
                 EmulatorConfig config, WorkRequestService workRequests, Clock clock) {
        this(tables, rows, config, workRequests, clock, OciEvents.NONE);
    }

    NosqlService(StorageBackend<String, StoredNosqlTable> tables, StorageBackend<String, StoredNosqlRow> rows,
                 EmulatorConfig config, WorkRequestService workRequests, Clock clock, OciEvents events) {
        this.events = new NosqlEvents(events);
        this.tables = tables;
        this.rows = rows;
        this.config = config;
        this.serviceRegistry = null;
        this.workRequests = workRequests;
        this.ociContext = OciContext.fromConfig(config);
        this.clock = clock;
    }

    void onStart(@Observes StartupEvent ev) {
        serviceRegistry.register(ServiceDescriptor.builder("nosql")
                .enabled(config.services().nosql().enabled())
                .storageKey("nosql")
                .resourceClasses(NosqlController.class, NosqlRowsController.class, NosqlDriverController.class)
                .build());
    }

    /**
     * Moves rows saved under the text of a TIMESTAMP key to the key of its instant, so state from
     * before that change is still found. When several spellings of one key were saved as separate
     * rows, the last one written is kept: the higher row version within one millisecond.
     *
     * @return the number of old keys removed
     */
    synchronized int rekeyTimestampRows() {
        long now = clock.millis();
        int moved = 0;
        for (Map.Entry<String, Map<String, StoredNosqlRow>> partition
                : TenancyAwareStorageBackend.entriesByPartition(rows).entrySet()) {
            Map<String, StoredNosqlRow> updates = new LinkedHashMap<>();
            List<String> oldKeys = new ArrayList<>();
            partition.getValue().forEach((key, row) -> {
                Optional<String> primaryKey = TenancyAwareStorageBackend.getIn(tables, partition.getKey(),
                        row.getTableId()).flatMap(table -> timestampKey(table, row));
                if (primaryKey.isEmpty() || primaryKey.get().equals(row.getPrimaryKey())) {
                    return;
                }
                oldKeys.add(key);
                String newKey = rowKey(row.getTableId(), primaryKey.get());
                StoredNosqlRow other = updates.getOrDefault(newKey, partition.getValue().get(newKey));
                if (other == null || other.expiredAt(now)
                        || !row.expiredAt(now) && writtenAfter(row, other)) {
                    updates.put(newKey, copyOf(row, primaryKey.get(), row.getValue()));
                }
            });
            if (!oldKeys.isEmpty()) {
                // The new keys first: a stop in between leaves both, and the next start finishes the move.
                TenancyAwareStorageBackend.putAllIn(rows, partition.getKey(), updates);
                TenancyAwareStorageBackend.deleteAllIn(rows, partition.getKey(), oldKeys);
                moved += oldKeys.size();
            }
        }
        if (moved > 0) {
            LOG.infov("Moved {0} NoSQL rows to the instant of their TIMESTAMP key", moved);
        }
        return moved;
    }

    private static boolean writtenAfter(StoredNosqlRow row, StoredNosqlRow other) {
        int byTime = Timestamps.compare(row.getTimeModified(), other.getTimeModified());
        return byTime > 0 || byTime == 0 && versionNumber(row) > versionNumber(other);
    }

    /** The row's key when a TIMESTAMP is part of it; empty otherwise, or when the row cannot give one. */
    private static Optional<String> timestampKey(StoredNosqlTable table, StoredNosqlRow row) {
        if (table.getPrimaryKey().stream().noneMatch(key -> "TIMESTAMP".equals(table.column(key).getBaseType()))) {
            return Optional.empty();
        }
        try {
            return Optional.of(canonicalKey(table, row.getValue()));
        } catch (OciException e) {
            LOG.warnv("Row {0} of NoSQL table {1} keeps its saved key: {2}", row.getPrimaryKey(), table.getName(),
                    e.getMessage());
            return Optional.empty();
        }
    }

    StorageBackend<String, StoredNosqlRow> rowStore() {
        return rows;
    }

    public record WorkRequestOutcome(String workRequestId, String tableId) {
    }

    // ── Tables ─────────────────────────────────────────────────────────────────

    public synchronized WorkRequestOutcome createTable(String name, String compartmentId, String ddlStatement,
                                                       StoredNosqlTable.Limits limits, Boolean autoReclaimable,
                                                       Map<String, String> freeformTags,
                                                       Map<String, Map<String, Object>> definedTags) {
        require(name, "name");
        require(compartmentId, "compartmentId");
        require(ddlStatement, "ddlStatement");
        if (!(parseDdl(ddlStatement) instanceof CreateTable create)) {
            throw OciException.invalidParameter("ddlStatement must be a CREATE TABLE statement");
        }
        if (!create.tableName().equalsIgnoreCase(name)) {
            throw OciException.invalidParameter("The table name " + create.tableName()
                    + " in ddlStatement does not match name " + name);
        }
        if (!TABLE_NAME.matcher(name).matches()) {
            throw OciException.invalidParameter("Invalid table name " + name + ": names start with a letter and"
                    + " hold only letters, digits and underscores; child tables are not supported");
        }
        Optional<StoredNosqlTable> existing = findByName(compartmentId, name);
        if (existing.isPresent()) {
            if (create.ifNotExists()) {
                return outcome("CREATE_TABLE", existing.get(), "CREATED");
            }
            throw new OciException("NotAuthorizedOrResourceAlreadyExists",
                    "Table " + name + " already exists in compartment " + compartmentId, 409);
        }
        StoredNosqlTable table = new StoredNosqlTable();
        table.setId(Ocids.generate("nosqltable", ociContext.realm(), ociContext.regionCode()));
        table.setCompartmentId(compartmentId);
        table.setName(name);
        String now = clock.instant().toString();
        table.setTimeCreated(now);
        table.setTimeUpdated(now);
        table.setLifecycleState("ACTIVE");
        table.setDdlStatement(ddlStatement);
        table.setAutoReclaimable(Boolean.TRUE.equals(autoReclaimable));
        table.setTableLimits(limits != null ? limits
                : new StoredNosqlTable.Limits(0, 0, ON_DEMAND_STORAGE_GB, "ON_DEMAND"));
        for (ColumnDef def : create.columns()) {
            Column column = column(def);
            table.getColumns().add(column);
            if (def.identity() != null) {
                StoredNosqlTable.Identity identity = new StoredNosqlTable.Identity();
                identity.setColumnName(def.name());
                identity.setAlways(def.identity().always());
                identity.setOnNull(def.identity().onNull());
                identity.setStart(def.identity().start());
                identity.setIncrement(def.identity().increment());
                table.setIdentity(identity);
                table.setIdentityNext(def.identity().start());
            }
        }
        table.setPrimaryKey(new ArrayList<>(create.primaryKey()));
        table.setShardKey(new ArrayList<>(create.shardKey()));
        if (create.ttl() != null) {
            table.setTtlValue(create.ttl().value());
            table.setTtlUnit(create.ttl().unit());
        }
        table.setFreeformTags(freeformTags);
        table.setDefinedTags(definedTags);
        table.setEtag(Etags.newEtag());
        tables.put(table.getId(), table);
        LOG.infov("createTable {0} ({1})", name, table.getId());
        events.table("createtable", table);
        return outcome("CREATE_TABLE", table, "CREATED");
    }

    /**
     * Resolves {@code tableNameOrId}: an OCID directly (DELETED tombstones included), or a name
     * within {@code compartmentId}, which a name lookup requires.
     */
    public StoredNosqlTable getTable(String tableNameOrId, String compartmentId) {
        require(tableNameOrId, "tableNameOrId");
        if (tableNameOrId.startsWith("ocid1.")) {
            StoredNosqlTable table = tables.get(tableNameOrId).orElseThrow(() -> tableNotFound(tableNameOrId));
            if (compartmentId != null && !compartmentId.equals(table.getCompartmentId())) {
                throw tableNotFound(tableNameOrId);
            }
            return table;
        }
        if (compartmentId == null || compartmentId.isBlank()) {
            throw OciException.missingParameter(
                    "compartmentId is required when tableNameOrId is a table name: " + tableNameOrId);
        }
        return findByName(compartmentId, tableNameOrId).orElseThrow(() -> tableNotFound(tableNameOrId));
    }

    private StoredNosqlTable liveTable(String tableNameOrId, String compartmentId) {
        StoredNosqlTable table = getTable(tableNameOrId, compartmentId);
        if ("DELETED".equals(table.getLifecycleState())) {
            throw tableNotFound(tableNameOrId);
        }
        return table;
    }

    private Optional<StoredNosqlTable> findByName(String compartmentId, String name) {
        return tables.scan(k -> true).stream()
                .filter(t -> compartmentId.equals(t.getCompartmentId()))
                .filter(t -> t.getName().equalsIgnoreCase(name))
                .filter(t -> !"DELETED".equals(t.getLifecycleState()))
                .findFirst();
    }

    /** DELETED tables are listed only when asked for by state, or with {@code ALL}. */
    public List<StoredNosqlTable> listTables(String compartmentId, String name, String lifecycleState,
                                             String sortBy, String sortOrder) {
        Comparator<StoredNosqlTable> order = "name".equals(sortBy)
                ? Comparator.comparing(t -> t.getName().toLowerCase(Locale.ROOT))
                : Timestamps.byTime(StoredNosqlTable::getTimeCreated);
        boolean descending = sortOrder == null ? !"name".equals(sortBy) : "DESC".equalsIgnoreCase(sortOrder);
        if (descending) {
            order = order.reversed();
        }
        return tables.scan(k -> true).stream()
                .filter(t -> compartmentId.equals(t.getCompartmentId()))
                .filter(t -> name == null || t.getName().equalsIgnoreCase(name))
                .filter(t -> stateMatches(t.getLifecycleState(), lifecycleState))
                .sorted(order)
                .toList();
    }

    private static boolean stateMatches(String state, String filter) {
        if (filter == null || filter.isBlank()) {
            return !"DELETED".equals(state);
        }
        return "ALL".equals(filter) || filter.equals(state);
    }

    public synchronized WorkRequestOutcome updateTable(String tableNameOrId, String compartmentId,
                                                       String ddlStatement, StoredNosqlTable.Limits limits,
                                                       Map<String, String> freeformTags,
                                                       Map<String, Map<String, Object>> definedTags,
                                                       String ifMatch) {
        StoredNosqlTable table = copyOf(liveTable(tableNameOrId, compartmentId));
        Etags.checkIfMatch(ifMatch, table.getEtag());
        List<String> droppedColumns = List.of();
        if (ddlStatement != null && !ddlStatement.isBlank()) {
            if (!(parseDdl(ddlStatement) instanceof AlterTable alter)) {
                throw OciException.invalidParameter("UpdateTable takes an ALTER TABLE statement");
            }
            if (!alter.tableName().equalsIgnoreCase(table.getName())) {
                throw OciException.invalidParameter("The table name " + alter.tableName()
                        + " in ddlStatement does not match table " + table.getName());
            }
            droppedColumns = alter(table, alter);
            table.setDdlStatement(ddlStatement);
        }
        if (limits != null) {
            table.setTableLimits(limits);
        }
        if (freeformTags != null) {
            table.setFreeformTags(freeformTags);
        }
        if (definedTags != null) {
            table.setDefinedTags(definedTags);
        }
        touch(table);
        removeColumnValues(table.getId(), droppedColumns);
        events.table("altertable", table);
        return outcome("UPDATE_TABLE", table, "UPDATED");
    }

    /** Applies {@code alter} to {@code table} and returns the names of the columns it dropped. */
    private static List<String> alter(StoredNosqlTable table, AlterTable alter) {
        List<String> droppedColumns = new ArrayList<>();
        for (String dropped : alter.dropped()) {
            Column column = table.column(dropped);
            if (column == null) {
                throw OciException.invalidParameter("Table " + table.getName() + " has no column " + dropped);
            }
            if (table.getPrimaryKey().stream().anyMatch(k -> k.equalsIgnoreCase(dropped))) {
                throw OciException.invalidParameter("Cannot drop the primary key column " + dropped);
            }
            if (table.getIdentity() != null && table.getIdentity().getColumnName().equalsIgnoreCase(dropped)) {
                table.setIdentity(null);
            }
            boolean indexed = table.getIndexes().stream()
                    .anyMatch(i -> i.getKeys().stream().anyMatch(k -> k.getColumnName().equalsIgnoreCase(dropped)));
            if (indexed) {
                throw OciException.invalidParameter("Cannot drop column " + dropped + ": an index uses it");
            }
            table.getColumns().remove(column);
            droppedColumns.add(column.getName());
        }
        for (ColumnDef added : alter.added()) {
            if (table.column(added.name()) != null) {
                throw OciException.invalidParameter("Table " + table.getName() + " already has a column "
                        + added.name());
            }
            table.getColumns().add(column(added));
        }
        if (alter.ttl() != null) {
            table.setTtlValue(alter.ttl().value());
            table.setTtlUnit(alter.ttl().unit());
        }
        return droppedColumns;
    }

    /**
     * Removes the values of dropped columns from the table's rows, so a column added later
     * under the same name starts from its default. Each changed row is stored as a new object:
     * a query reading the old one is not disturbed.
     */
    private void removeColumnValues(String tableId, List<String> droppedColumns) {
        if (droppedColumns.isEmpty()) {
            return;
        }
        String prefix = tableId + "|";
        for (StoredNosqlRow row : rows.scan(k -> k.startsWith(prefix))) {
            if (droppedColumns.stream().noneMatch(row.getValue()::containsKey)) {
                continue;
            }
            Map<String, Object> value = new LinkedHashMap<>(row.getValue());
            droppedColumns.forEach(value::remove);
            rows.put(rowKey(row.getTableId(), row.getPrimaryKey()), copyOf(row, row.getPrimaryKey(), value));
        }
    }

    private static StoredNosqlRow copyOf(StoredNosqlRow row, String primaryKey, Map<String, Object> value) {
        StoredNosqlRow copy = new StoredNosqlRow();
        copy.setTableId(row.getTableId());
        copy.setPrimaryKey(primaryKey);
        copy.setValue(value);
        copy.setVersion(row.getVersion());
        copy.setExpiresAt(row.getExpiresAt());
        copy.setTimeModified(row.getTimeModified());
        return copy;
    }

    public synchronized WorkRequestOutcome deleteTable(String tableNameOrId, String compartmentId,
                                                       Boolean isIfExists, String ifMatch) {
        StoredNosqlTable table;
        try {
            table = copyOf(liveTable(tableNameOrId, compartmentId));
        } catch (OciException e) {
            if (Boolean.TRUE.equals(isIfExists) && e.getHttpStatus() == 404) {
                String wr = workRequests.succeeded(WR_SERVICE, "DELETE_TABLE", compartmentId, List.of());
                return new WorkRequestOutcome(wr, null);
            }
            throw e;
        }
        Etags.checkIfMatch(ifMatch, table.getEtag());
        deleteRowsOf(table.getId());
        table.setLifecycleState("DELETED");
        table.setIndexes(new ArrayList<>());
        touch(table);
        LOG.infov("deleteTable {0} ({1})", table.getName(), table.getId());
        events.table("droptable", table);
        return outcome("DELETE_TABLE", table, "DELETED");
    }

    /**
     * ChangeTableCompartment. The work request operation enum has no move operation, so the
     * move reports UPDATE_TABLE.
     */
    public synchronized WorkRequestOutcome changeCompartment(String tableNameOrId, String fromCompartmentId,
                                                             String toCompartmentId, String ifMatch) {
        require(toCompartmentId, "toCompartmentId");
        StoredNosqlTable table = copyOf(liveTable(tableNameOrId, fromCompartmentId));
        Etags.checkIfMatch(ifMatch, table.getEtag());
        if (!toCompartmentId.equals(table.getCompartmentId())
                && findByName(toCompartmentId, table.getName()).isPresent()) {
            throw new OciException("NotAuthorizedOrResourceAlreadyExists", "Table " + table.getName()
                    + " already exists in compartment " + toCompartmentId, 409);
        }
        String from = table.getCompartmentId();
        table.setCompartmentId(toCompartmentId);
        touch(table);
        events.moved(table, from);
        return outcome("UPDATE_TABLE", table, "UPDATED");
    }

    // ── Indexes ────────────────────────────────────────────────────────────────

    public synchronized WorkRequestOutcome createIndex(String tableNameOrId, String compartmentId, String name,
                                                       List<IndexKey> keys, Boolean isIfNotExists) {
        require(name, "name");
        if (keys == null || keys.isEmpty()) {
            throw OciException.missingParameter("keys is required");
        }
        StoredNosqlTable table = copyOf(liveTable(tableNameOrId, compartmentId));
        if (table.index(name) != null) {
            if (Boolean.TRUE.equals(isIfNotExists)) {
                return outcome("UPDATE_TABLE", table, "UPDATED");
            }
            throw new OciException("NotAuthorizedOrResourceAlreadyExists",
                    "Index " + name + " already exists on table " + table.getName(), 409);
        }
        List<IndexKey> resolved = new ArrayList<>();
        for (IndexKey key : keys) {
            if (key.getColumnName() == null || key.getColumnName().isBlank()) {
                throw OciException.missingParameter("keys[].columnName is required");
            }
            Column column = table.column(key.getColumnName());
            if (column == null) {
                throw OciException.invalidParameter("Table " + table.getName() + " has no column "
                        + key.getColumnName());
            }
            if (key.getJsonPath() != null && !"JSON".equals(column.getBaseType())) {
                throw OciException.invalidParameter("jsonPath is only valid on a JSON column; "
                        + column.getName() + " is " + column.getType());
            }
            resolved.add(new IndexKey(key.getColumnName(), key.getJsonPath(), key.getJsonFieldType()));
        }
        Index index = new Index();
        index.setName(name);
        index.setKeys(resolved);
        index.setLifecycleState("ACTIVE");
        index.setTimeCreated(clock.instant().toString());
        index.setEtag(Etags.newEtag());
        table.getIndexes().add(index);
        touch(table);
        events.table("createindex", table);
        return outcome("UPDATE_TABLE", table, "UPDATED");
    }

    public Index getIndex(StoredNosqlTable table, String indexName) {
        Index index = table.index(indexName);
        if (index == null || "DELETED".equals(table.getLifecycleState())) {
            throw OciException.notAuthorizedOrNotFound(
                    "Authorization failed or requested resource not found: index " + indexName);
        }
        return index;
    }

    public List<Index> listIndexes(StoredNosqlTable table, String name, String lifecycleState, String sortBy,
                                   String sortOrder) {
        Comparator<Index> order = "timeCreated".equals(sortBy)
                ? Timestamps.byTime(Index::getTimeCreated)
                : Comparator.comparing(i -> i.getName().toLowerCase(Locale.ROOT));
        if ("DESC".equalsIgnoreCase(sortOrder)) {
            order = order.reversed();
        }
        return table.getIndexes().stream()
                .filter(i -> name == null || i.getName().equalsIgnoreCase(name))
                .filter(i -> lifecycleState == null || "ALL".equals(lifecycleState)
                        || lifecycleState.equals(i.getLifecycleState()))
                .sorted(order)
                .toList();
    }

    public synchronized WorkRequestOutcome deleteIndex(String tableNameOrId, String compartmentId,
                                                       String indexName, Boolean isIfExists, String ifMatch) {
        StoredNosqlTable table = copyOf(liveTable(tableNameOrId, compartmentId));
        Index index = table.index(indexName);
        if (index == null) {
            if (Boolean.TRUE.equals(isIfExists)) {
                return outcome("UPDATE_TABLE", table, "UPDATED");
            }
            throw OciException.notAuthorizedOrNotFound(
                    "Authorization failed or requested resource not found: index " + indexName);
        }
        Etags.checkIfMatch(ifMatch, index.getEtag());
        table.getIndexes().remove(index);
        touch(table);
        events.table("dropindex", table);
        return outcome("UPDATE_TABLE", table, "UPDATED");
    }

    // ── Rows ───────────────────────────────────────────────────────────────────

    /** UpdateRowResult: a failed condition is a 200 with a null {@code version}, not an error. */
    public record PutOutcome(String version, String existingVersion, Map<String, Object> existingValue,
                             String generatedValue) {
    }

    public synchronized PutOutcome putRow(String tableNameOrId, String compartmentId, Map<String, Object> value,
                                          String option, Boolean isGetReturnRow, Integer ttlDays,
                                          Boolean isTtlUseTableDefault, Boolean isExactMatch, String ifMatch) {
        if (ttlDays != null && ttlDays < 0) {
            throw OciException.invalidParameter("ttl must not be negative");
        }
        return putRowWithTtl(tableNameOrId, compartmentId, value, option, isGetReturnRow,
                ttlDays == null ? null : Duration.ofDays(ttlDays), isTtlUseTableDefault, isExactMatch, ifMatch);
    }

    /**
     * PutRow with the time to live as a duration, which the driver protocol states in hours or days.
     * A zero {@code ttl} means the row never expires; a null one keeps the existing row's expiry, or
     * gives a new row the table default.
     */
    public synchronized PutOutcome putRowWithTtl(String tableNameOrId, String compartmentId,
                                                 Map<String, Object> value, String option, Boolean isGetReturnRow,
                                                 Duration ttl, Boolean isTtlUseTableDefault, Boolean isExactMatch,
                                                 String ifMatch) {
        StoredNosqlTable table = liveTable(tableNameOrId, compartmentId);
        checkPutOptions(option, ttl);
        BuiltRow built = buildRow(table, value, isExactMatch);
        PutOutcome outcome = applyPut(table, built, option, Boolean.TRUE.equals(isGetReturnRow), ttl,
                Boolean.TRUE.equals(isTtlUseTableDefault), ifMatch, null);
        tables.put(table.getId(), table);
        return outcome;
    }

    private static void checkPutOptions(String option, Duration ttl) {
        if (option != null && !"IF_ABSENT".equals(option) && !"IF_PRESENT".equals(option)) {
            throw OciException.invalidParameter("option must be IF_ABSENT or IF_PRESENT, got " + option);
        }
        if (ttl != null && ttl.isNegative()) {
            throw OciException.invalidParameter("ttl must not be negative");
        }
    }

    /** A put's row as stored, its canonical primary key, and the identity or UUID value it generated. */
    private record BuiltRow(Map<String, Object> row, String primaryKey, String generated) {
    }

    private static BuiltRow buildRow(StoredNosqlTable table, Map<String, Object> value, Boolean isExactMatch) {
        if (value == null) {
            throw OciException.missingParameter("value is required");
        }
        Map<String, Object> input = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : value.entrySet()) {
            Column column = table.column(entry.getKey());
            if (column == null) {
                if (Boolean.TRUE.equals(isExactMatch)) {
                    throw OciException.invalidParameter("Table " + table.getName() + " has no column "
                            + entry.getKey());
                }
                continue;
            }
            input.put(column.getName(), entry.getValue());
        }
        Map<String, Object> row = new LinkedHashMap<>();
        String generated = null;
        StoredNosqlTable.Identity identity = table.getIdentity();
        for (Column column : table.getColumns()) {
            String name = column.getName();
            boolean present = input.containsKey(name);
            Object raw = input.get(name);
            if (identity != null && identity.getColumnName().equalsIgnoreCase(name)) {
                if (identity.isAlways() && present) {
                    throw OciException.invalidParameter("Column " + name
                            + " is GENERATED ALWAYS AS IDENTITY and cannot be given a value");
                }
                if (!present || (identity.isOnNull() && raw == null)) {
                    raw = nextIdentity(table, column);
                    generated = String.valueOf(raw);
                    present = true;
                }
            } else if (column.isAsUuid() && column.isUuidGenerated() && (!present || raw == null)) {
                raw = UUID.randomUUID().toString();
                generated = (String) raw;
                present = true;
            }
            if (!present) {
                if (Boolean.TRUE.equals(isExactMatch)) {
                    throw OciException.invalidParameter("value has no field for column " + name
                            + " and isExactMatch is true");
                }
                raw = defaultValue(column);
            }
            row.put(name, columnValue(column, raw));
        }
        return new BuiltRow(row, canonicalKey(table, row), generated);
    }

    private static Object nextIdentity(StoredNosqlTable table, Column column) {
        long next = table.getIdentityNext();
        table.setIdentityNext(next + table.getIdentity().getIncrement());
        return narrowIdentity(column, next);
    }

    /** The value a row stores when a write gives {@code column} the value {@code raw}. */
    private static Object columnValue(Column column, Object raw) {
        if (raw == null) {
            if (!column.isNullable()) {
                throw OciException.invalidParameter("Column " + column.getName() + " may not be null");
            }
            return null;
        }
        return coerce(column, raw);
    }

    /**
     * Writes a built row unless its condition fails. When {@code undo} is given, the row's prior
     * state is recorded in it before the write, so a WriteMultiple can put it back.
     */
    private PutOutcome applyPut(StoredNosqlTable table, BuiltRow built, String option, boolean returnRow,
                                Duration ttl, boolean useTableDefault, String ifMatch,
                                Map<String, StoredNosqlRow> undo) {
        String primaryKey = built.primaryKey();
        StoredNosqlRow existing = liveRow(table.getId(), primaryKey);
        boolean versionMismatch = ifMatch != null && !ifMatch.isBlank()
                && (existing == null || !unquote(ifMatch).equals(existing.getVersion()));
        boolean optionFailed = ("IF_ABSENT".equals(option) && existing != null)
                || ("IF_PRESENT".equals(option) && existing == null);
        if (versionMismatch || optionFailed) {
            return new PutOutcome(null,
                    returnRow && existing != null ? existing.getVersion() : null,
                    returnRow && existing != null ? project(table, existing) : null, null);
        }
        long now = clock.millis();
        StoredNosqlRow stored = storedRow(table, primaryKey, built.row(),
                expiry(table, existing, ttl, useTableDefault, now), now);
        remember(undo, table.getId(), primaryKey);
        rows.put(rowKey(table.getId(), primaryKey), stored);
        return new PutOutcome(stored.getVersion(), null, null, built.generated());
    }

    /** When a row written at {@code now} expires; null when it never does. */
    private static Long expiry(StoredNosqlTable table, StoredNosqlRow existing, Duration ttl,
                               boolean useTableDefault, long now) {
        if (ttl != null) {
            return ttl.isZero() ? null : (Long) (now + ttl.toMillis());
        }
        return existing == null || useTableDefault ? tableDefaultExpiry(table, now) : existing.getExpiresAt();
    }

    private static StoredNosqlRow storedRow(StoredNosqlTable table, String primaryKey, Map<String, Object> value,
                                            Long expiresAt, long now) {
        StoredNosqlRow stored = new StoredNosqlRow();
        stored.setTableId(table.getId());
        stored.setPrimaryKey(primaryKey);
        stored.setValue(value);
        stored.setVersion(nextVersion(table));
        stored.setExpiresAt(expiresAt);
        stored.setTimeModified(Instant.ofEpochMilli(now).toString());
        return stored;
    }

    private void remember(Map<String, StoredNosqlRow> undo, String tableId, String primaryKey) {
        if (undo == null) {
            return;
        }
        String key = rowKey(tableId, primaryKey);
        if (!undo.containsKey(key)) {
            undo.put(key, rows.get(key).orElse(null));
        }
    }

    public record RowRead(Map<String, Object> value, String version, Long expiresAt, String timeModified) {
    }

    /** The row with {@code key}, or empty when there is none (or it has expired). */
    public synchronized Optional<RowRead> getRow(String tableNameOrId, String compartmentId, List<String> key) {
        StoredNosqlTable table = liveTable(tableNameOrId, compartmentId);
        return readRow(table, canonicalKey(table, parseKey(table, key)));
    }

    /** GetRow with the key as typed column values, as the driver protocol sends it. */
    public synchronized Optional<RowRead> getRowByKey(String tableNameOrId, String compartmentId, Map<String, Object> key) {
        StoredNosqlTable table = liveTable(tableNameOrId, compartmentId);
        return readRow(table, canonicalKey(table, typedKey(table, key)));
    }

    private Optional<RowRead> readRow(StoredNosqlTable table, String primaryKey) {
        StoredNosqlRow row = liveRow(table.getId(), primaryKey);
        if (row == null) {
            return Optional.empty();
        }
        return Optional.of(new RowRead(project(table, row), row.getVersion(), row.getExpiresAt(),
                row.getTimeModified()));
    }

    public record DeleteOutcome(boolean success, String existingVersion, Map<String, Object> existingValue) {
    }

    public synchronized DeleteOutcome deleteRow(String tableNameOrId, String compartmentId, List<String> key,
                                                Boolean isGetReturnRow, String ifMatch) {
        StoredNosqlTable table = liveTable(tableNameOrId, compartmentId);
        return deleteRow(table, canonicalKey(table, parseKey(table, key)), isGetReturnRow, ifMatch);
    }

    /** DeleteRow with the key as typed column values, as the driver protocol sends it. */
    public synchronized DeleteOutcome deleteRowByKey(String tableNameOrId, String compartmentId,
                                                     Map<String, Object> key, Boolean isGetReturnRow,
                                                     String ifMatch) {
        StoredNosqlTable table = liveTable(tableNameOrId, compartmentId);
        return deleteRow(table, canonicalKey(table, typedKey(table, key)), isGetReturnRow, ifMatch);
    }

    private DeleteOutcome deleteRow(StoredNosqlTable table, String primaryKey, Boolean isGetReturnRow,
                                    String ifMatch) {
        return deleteRow(table, primaryKey, isGetReturnRow, ifMatch, null);
    }

    private DeleteOutcome deleteRow(StoredNosqlTable table, String primaryKey, Boolean isGetReturnRow,
                                    String ifMatch, Map<String, StoredNosqlRow> undo) {
        StoredNosqlRow existing = liveRow(table.getId(), primaryKey);
        if (existing == null) {
            return new DeleteOutcome(false, null, null);
        }
        if (ifMatch != null && !ifMatch.isBlank() && !unquote(ifMatch).equals(existing.getVersion())) {
            boolean returnRow = Boolean.TRUE.equals(isGetReturnRow);
            return new DeleteOutcome(false, returnRow ? existing.getVersion() : null,
                    returnRow ? project(table, existing) : null);
        }
        remember(undo, table.getId(), primaryKey);
        rows.delete(rowKey(table.getId(), primaryKey));
        return new DeleteOutcome(true, null, null);
    }

    // ── WriteMultiple, MultiDelete ─────────────────────────────────────────────

    /** One operation of a WriteMultiple: a put or a delete, and whether its failure aborts the batch. */
    public sealed interface WriteOp permits PutOp, DeleteOp {
        boolean returnRow();

        boolean abortIfUnsuccessful();
    }

    /** A put as PutRow takes it: {@code option} IF_ABSENT, IF_PRESENT or null, {@code ifMatch} a version. */
    public record PutOp(Map<String, Object> value, String option, Duration ttl, boolean useTableDefaultTtl,
                        boolean exactMatch, String ifMatch, boolean returnRow, boolean abortIfUnsuccessful)
            implements WriteOp {
    }

    /** A delete by full primary key, optionally only if the row has version {@code ifMatch}. */
    public record DeleteOp(Map<String, Object> key, String ifMatch, boolean returnRow, boolean abortIfUnsuccessful)
            implements WriteOp {
    }

    /** The result of one WriteMultiple operation; {@code version} is set for a successful put. */
    public record OpOutcome(boolean success, String version, String existingVersion,
                            Map<String, Object> existingValue, String generatedValue) {
    }

    /**
     * Every operation's result in order, or, when an {@code abortIfUnsuccessful} operation failed,
     * {@code failedIndex} and that single operation's result.
     */
    public record WriteMultipleOutcome(int failedIndex, List<OpOutcome> results) {
        public boolean success() {
            return failedIndex < 0;
        }
    }

    /**
     * Applies puts and deletes on one table atomically. Every operation must address the same
     * shard key, the shard key columns of the primary key (all of it when the table declares no
     * SHARD). The operations are checked first and then applied in order, each seeing the ones
     * before it; when one marked {@code abortIfUnsuccessful} fails, the rows already written are
     * put back as they were and nothing of the batch remains.
     */
    public synchronized WriteMultipleOutcome writeMultiple(String tableNameOrId, String compartmentId,
                                                           List<WriteOp> ops) {
        StoredNosqlTable table = liveTable(tableNameOrId, compartmentId);
        if (ops == null || ops.isEmpty()) {
            throw OciException.invalidParameter("A WriteMultiple request needs at least one operation");
        }
        List<Object> prepared = new ArrayList<>();
        List<Object> shardKey = null;
        for (int i = 0; i < ops.size(); i++) {
            WriteOp op = ops.get(i);
            Map<String, Object> keyValues;
            switch (op) {
                case PutOp put -> {
                    checkPutOptions(put.option(), put.ttl());
                    BuiltRow built = buildRow(table, put.value(), put.exactMatch());
                    prepared.add(built);
                    keyValues = built.row();
                }
                case DeleteOp delete -> {
                    keyValues = typedKey(table, delete.key());
                    prepared.add(canonicalKey(table, keyValues));
                }
            }
            List<Object> opShardKey = shardKeyOf(table, keyValues);
            if (shardKey == null) {
                shardKey = opShardKey;
            } else if (!sameShardKey(table, shardKey, opShardKey)) {
                throw OciException.invalidParameter("All operations of a WriteMultiple request must share the"
                        + " same shard key " + shardKeyColumns(table) + " of table " + table.getName()
                        + ": operation " + i + " has " + opShardKey + ", operation 0 has " + shardKey);
            }
        }
        Map<String, StoredNosqlRow> undo = new LinkedHashMap<>();
        List<OpOutcome> results = new ArrayList<>();
        try {
            for (int i = 0; i < ops.size(); i++) {
                WriteOp op = ops.get(i);
                OpOutcome result = switch (op) {
                    case PutOp put -> {
                        PutOutcome outcome = applyPut(table, (BuiltRow) prepared.get(i), put.option(),
                                put.returnRow(), put.ttl(), put.useTableDefaultTtl(), put.ifMatch(), undo);
                        yield new OpOutcome(outcome.version() != null, outcome.version(),
                                outcome.existingVersion(), outcome.existingValue(), outcome.generatedValue());
                    }
                    case DeleteOp delete -> {
                        DeleteOutcome outcome = deleteRow(table, (String) prepared.get(i), delete.returnRow(),
                                delete.ifMatch(), undo);
                        yield new OpOutcome(outcome.success(), null, outcome.existingVersion(),
                                outcome.existingValue(), null);
                    }
                };
                if (!result.success() && op.abortIfUnsuccessful()) {
                    restore(undo);
                    tables.put(table.getId(), table);
                    return new WriteMultipleOutcome(i, List.of(result));
                }
                results.add(result);
            }
        } catch (RuntimeException e) {
            restore(undo);
            throw e;
        }
        tables.put(table.getId(), table);
        return new WriteMultipleOutcome(-1, results);
    }

    private void restore(Map<String, StoredNosqlRow> undo) {
        for (Map.Entry<String, StoredNosqlRow> entry : undo.entrySet()) {
            if (entry.getValue() == null) {
                rows.delete(entry.getKey());
            } else {
                rows.put(entry.getKey(), entry.getValue());
            }
        }
    }

    /** The shard key columns: those the DDL names in SHARD(...), else the whole primary key. */
    static List<String> shardKeyColumns(StoredNosqlTable table) {
        List<String> shard = table.getShardKey();
        return shard == null || shard.isEmpty() ? table.getPrimaryKey() : shard;
    }

    /** The shard key values of a row or key, in shard key order; a missing one is an error. */
    static List<Object> shardKeyOf(StoredNosqlTable table, Map<String, Object> values) {
        List<Object> key = new ArrayList<>();
        for (String column : shardKeyColumns(table)) {
            Object value = values.get(column);
            if (value == null) {
                throw OciException.invalidParameter("The shard key column " + column + " has no value");
            }
            key.add(value);
        }
        return key;
    }

    private static boolean sameShardKey(StoredNosqlTable table, List<Object> a, List<Object> b) {
        List<String> columns = shardKeyColumns(table);
        for (int i = 0; i < a.size(); i++) {
            if (compareKeyValues(table.column(columns.get(i)), a.get(i), b.get(i)) != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * The least significant key component of a MultiDelete: the primary key column after the
     * given partial key, between {@code start} and {@code end} (either may be null).
     */
    public record KeyRange(String column, Object start, boolean startInclusive, Object end, boolean endInclusive) {
    }

    /** Rows deleted, and whether matching rows remain because {@code maxRows} was reached. */
    public record MultiDeleteOutcome(int deleted, boolean more) {
    }

    /**
     * Deletes the rows matching a partial primary key and an optional range on the next key
     * column, in primary key order, at most {@code maxRows} of them (0 for no limit). The partial
     * key must hold a leading run of the primary key columns that covers the whole shard key.
     */
    public synchronized MultiDeleteOutcome multiDelete(String tableNameOrId, String compartmentId,
                                                       Map<String, Object> partialKey, KeyRange range, int maxRows) {
        StoredNosqlTable table = liveTable(tableNameOrId, compartmentId);
        Map<String, Object> key = checkPartialKey(table, partialKey);
        KeyRange typedRange = checkRange(table, key.size(), range);
        List<Map<String, Object>> matching = liveRows(table).stream()
                .filter(row -> matchesPartialKey(table, row, key))
                .filter(row -> typedRange == null
                        || inRange(table.column(typedRange.column()), row.get(typedRange.column()), typedRange))
                .toList();
        int count = maxRows > 0 ? Math.min(maxRows, matching.size()) : matching.size();
        for (Map<String, Object> row : matching.subList(0, count)) {
            rows.delete(rowKey(table.getId(), canonicalKey(table, row)));
        }
        return new MultiDeleteOutcome(count, count < matching.size());
    }

    /** Checks a MultiDelete key: a leading run of primary key columns, the whole shard key included. */
    static Map<String, Object> checkPartialKey(StoredNosqlTable table, Map<String, Object> partialKey) {
        Map<String, Object> typed = partialKey == null || partialKey.isEmpty() ? Map.of()
                : typedKey(table, partialKey);
        List<String> primaryKey = table.getPrimaryKey();
        Map<String, Object> ordered = new LinkedHashMap<>();
        for (String column : primaryKey.subList(0, typed.size())) {
            if (!typed.containsKey(column)) {
                throw OciException.invalidParameter("The key of a MultiDelete must name the leading primary key"
                        + " columns " + primaryKey.subList(0, typed.size()) + " of table " + table.getName()
                        + ", got " + typed.keySet());
            }
            ordered.put(column, typed.get(column));
        }
        List<String> shard = shardKeyColumns(table);
        if (ordered.size() < shard.size()) {
            throw OciException.invalidParameter("The key of a MultiDelete must contain every shard key column "
                    + shard + " of table " + table.getName() + ", got " + typed.keySet());
        }
        return ordered;
    }

    private static KeyRange checkRange(StoredNosqlTable table, int keyColumns, KeyRange range) {
        if (range == null) {
            return null;
        }
        List<String> primaryKey = table.getPrimaryKey();
        if (keyColumns >= primaryKey.size()) {
            throw OciException.invalidParameter("A MultiDelete range needs a key that leaves a primary key column"
                    + " unspecified, but the key names all of " + primaryKey);
        }
        String next = primaryKey.get(keyColumns);
        if (range.column() == null || !next.equalsIgnoreCase(range.column())) {
            throw OciException.invalidParameter("A MultiDelete range must be on " + next
                    + ", the primary key column after the key, not " + range.column());
        }
        if (range.start() == null && range.end() == null) {
            throw OciException.invalidParameter("A MultiDelete range needs a start or an end value");
        }
        Column column = table.column(next);
        return new KeyRange(next, range.start() == null ? null : coerce(column, range.start()),
                range.startInclusive(), range.end() == null ? null : coerce(column, range.end()),
                range.endInclusive());
    }

    private static boolean matchesPartialKey(StoredNosqlTable table, Map<String, Object> row,
                                             Map<String, Object> key) {
        for (Map.Entry<String, Object> entry : key.entrySet()) {
            if (compareKeyValues(table.column(entry.getKey()), row.get(entry.getKey()), entry.getValue()) != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean inRange(Column column, Object value, KeyRange range) {
        if (range.start() != null) {
            int cmp = compareKeyValues(column, value, range.start());
            if (cmp < 0 || (cmp == 0 && !range.startInclusive())) {
                return false;
            }
        }
        if (range.end() != null) {
            int cmp = compareKeyValues(column, value, range.end());
            return cmp < 0 || (cmp == 0 && range.endInclusive());
        }
        return true;
    }

    /**
     * Compares two values of a key column. TIMESTAMP values are stored as the text they were
     * written with, whose fraction digits vary, so they compare by the instant they name at the
     * column's precision: two values are equal exactly when {@link #canonicalKey} gives them one key.
     */
    static int compareKeyValues(Column column, Object a, Object b) {
        if (column != null && "TIMESTAMP".equals(column.getBaseType())
                && a instanceof String left && b instanceof String right) {
            Optional<Instant> leftInstant = NosqlTimestamps.parse(left);
            Optional<Instant> rightInstant = NosqlTimestamps.parse(right);
            if (leftInstant.isPresent() && rightInstant.isPresent()) {
                int precision = NosqlTimestamps.precisionOf(column.getType());
                return NosqlTimestamps.round(leftInstant.get(), precision)
                        .compareTo(NosqlTimestamps.round(rightInstant.get(), precision));
            }
        }
        return NosqlQueryEvaluator.compareValues(a, b);
    }

    /** Deletes every row whose time to live has passed; the TTL sweeper calls it per partition. */
    public synchronized int purgeExpired(long nowMillis) {
        List<StoredNosqlRow> expired = rows.scan(k -> true).stream().filter(r -> r.expiredAt(nowMillis)).toList();
        for (StoredNosqlRow row : expired) {
            rows.delete(rowKey(row.getTableId(), row.getPrimaryKey()));
        }
        if (!expired.isEmpty()) {
            LOG.debugv("Removed {0} expired NoSQL rows", expired.size());
        }
        return expired.size();
    }

    // ── Query ──────────────────────────────────────────────────────────────────

    /**
     * The results of a statement, all of them. {@code pageable} is false for a statement that wrote:
     * running it again for a next page would write again.
     */
    public record QueryOutcome(List<Map<String, Object>> items, int rowsRead, int rowsWritten, boolean pageable) {
    }

    public synchronized QueryOutcome query(String compartmentId, String statement, Boolean isPrepared,
                                           Map<String, Object> variables) {
        return query(compartmentId, statement, isPrepared, variables, false);
    }

    /**
     * Runs a SELECT, INSERT, UPSERT, UPDATE or DELETE. A statement that writes is evaluated in full
     * before its first write and stored as one change, so a refused one leaves every row as it was.
     *
     * @param nextPage whether the caller asks for more results of a statement it has already run, which
     *                 only a SELECT has
     */
    public synchronized QueryOutcome query(String compartmentId, String statement, Boolean isPrepared,
                                           Map<String, Object> variables, boolean nextPage) {
        require(compartmentId, "compartmentId");
        require(statement, "statement");
        String text = Boolean.TRUE.equals(isPrepared) ? decodePrepared(statement) : statement;
        Statement parsed = parseQuery(text);
        StoredNosqlTable table = liveTable(parsed.tableName(), compartmentId);
        try {
            if (parsed instanceof SelectQuery select) {
                List<Map<String, Object>> values = liveRows(table);
                List<Map<String, Object>> items = new NosqlQueryEvaluator(select, variables, columnNames(table),
                        pathTypes(table)).execute(values);
                return new QueryOutcome(items, values.size(), 0, true);
            }
            if (nextPage) {
                throw new NosqlSyntaxException("A statement that writes rows returns all its results at once"
                        + " and has no next page");
            }
            NosqlDml.check(table, parsed);
            NosqlQueryEvaluator evaluator = NosqlQueryEvaluator.forWrite(NosqlDml.scope(parsed), variables,
                    columnNames(table), pathTypes(table));
            NosqlDml.expressions(parsed).forEach(evaluator::requireBound);
            NosqlQueryEvaluator returning = parsed.projection() == null ? null
                    : NosqlQueryEvaluator.forWrite(parsed.projection(), variables, columnNames(table),
                            pathTypes(table));
            return switch (parsed) {
                case InsertStatement insert -> insert(table, insert, evaluator, returning);
                case UpdateStatement update -> update(table, update, evaluator, returning);
                case DeleteStatement ignored -> delete(table, evaluator, returning);
                case SelectQuery select -> throw new IllegalStateException("Not a write: " + select);
            };
        } catch (NosqlSyntaxException e) {
            throw OciException.invalidParameter(e.getMessage());
        }
    }

    private static List<String> columnNames(StoredNosqlTable table) {
        return table.getColumns().stream().map(Column::getName).toList();
    }

    /** What the paths of a statement mean in {@code table}, each path worked out once. */
    private static PathTypes pathTypes(StoredNosqlTable table) {
        Map<List<String>, OptionalInt> precisions = new HashMap<>();
        Map<List<String>, List<String>> declared = new HashMap<>();
        return new PathTypes() {
            @Override
            public OptionalInt timestampPrecision(List<String> path) {
                return precisions.computeIfAbsent(path, p -> NosqlService.timestampPrecision(table, p));
            }

            @Override
            public List<String> declared(List<String> path) {
                return declared.computeIfAbsent(path, p -> declaredPath(table, p));
            }
        };
    }

    private QueryOutcome insert(StoredNosqlTable table, InsertStatement insert, NosqlQueryEvaluator evaluator,
                                NosqlQueryEvaluator returning) {
        List<String> columns = NosqlDml.insertColumns(table, insert);
        Map<String, Object> value = new LinkedHashMap<>();
        for (int i = 0; i < columns.size(); i++) {
            Expr expr = insert.values().get(i);
            if (expr != null) {
                Object given = evaluator.value(expr, Map.of());
                value.put(columns.get(i), given == NosqlQueryEvaluator.MISSING ? null : given);
            }
        }
        Duration ttl = insert.ttl() == null ? null : NosqlDml.timeToLive(evaluator, insert.ttl(), Map.of());
        BuiltRow built = buildRow(table, value, false);
        StoredNosqlRow existing = liveRow(table.getId(), built.primaryKey());
        boolean written = existing == null || insert.upsert();
        List<Map<String, Object>> items = returning == null
                ? List.of(Map.of("NumRowsInserted", existing == null ? 1 : 0))
                : returning.execute(List.of(written ? built.row() : project(table, existing)));
        if (!written) {
            return new QueryOutcome(items, 1, 0, false);
        }
        long now = clock.millis();
        Long expiresAt = expiry(table, existing, ttl, insert.ttl() != null, now);
        write(table, List.of(storedRow(table, built.primaryKey(), built.row(), expiresAt, now)));
        return new QueryOutcome(items, 0, 1, false);
    }

    /** A row an UPDATE changes, before it is given its new version. */
    private record UpdatedRow(String primaryKey, Map<String, Object> value, Long expiresAt) {
    }

    private QueryOutcome update(StoredNosqlTable table, UpdateStatement update, NosqlQueryEvaluator evaluator,
                                NosqlQueryEvaluator returning) {
        long now = clock.millis();
        int matched = 0;
        List<UpdatedRow> updated = new ArrayList<>();
        List<Map<String, Object>> returned = new ArrayList<>();
        for (LiveRow row : liveRowsOf(table)) {
            if (!evaluator.matches(row.value())) {
                continue;
            }
            matched++;
            Map<String, Object> value = new LinkedHashMap<>(row.value());
            boolean changed = false;
            for (SetClause set : update.sets()) {
                Object given = evaluator.value(set.value(), value);
                changed |= given != NosqlQueryEvaluator.MISSING
                        && setColumn(table, NosqlDml.columnPath(update.scope(), set.target()), given, value);
            }
            Long expiresAt = row.stored().getExpiresAt();
            if (update.ttl() != null) {
                Duration ttl = NosqlDml.timeToLive(evaluator, update.ttl(), value);
                Long newExpiry = expiry(table, row.stored(), ttl, true, now);
                changed |= ttl != null || newExpiry != null || expiresAt != null;
                expiresAt = newExpiry;
            }
            if (changed) {
                updated.add(new UpdatedRow(row.stored().getPrimaryKey(), value, expiresAt));
            }
            if (returning != null) {
                returned.addAll(returning.execute(List.of(value)));
            }
        }
        write(table, updated.stream()
                .map(row -> storedRow(table, row.primaryKey(), row.value(), row.expiresAt(), now)).toList());
        List<Map<String, Object>> items = returning == null
                ? List.of(Map.of("NumRowsUpdated", updated.size())) : returned;
        return new QueryOutcome(items, Math.max(1, matched), updated.size(), false);
    }

    /** Applies one SET clause to {@code row}; false when the row has nothing at the clause's path. */
    private static boolean setColumn(StoredNosqlTable table, List<String> path, Object given,
                                     Map<String, Object> row) {
        Column column = table.column(path.getFirst());
        Object raw = NosqlDml.replaceMember(column, path, row.get(column.getName()), given);
        if (raw == NosqlQueryEvaluator.MISSING) {
            return false;
        }
        StoredNosqlTable.Identity identity = table.getIdentity();
        if (raw == null && identity != null && identity.isOnNull()
                && identity.getColumnName().equalsIgnoreCase(column.getName())) {
            raw = nextIdentity(table, column);
        }
        row.put(column.getName(), columnValue(column, raw));
        return true;
    }

    private QueryOutcome delete(StoredNosqlTable table, NosqlQueryEvaluator evaluator,
                                NosqlQueryEvaluator returning) {
        List<LiveRow> scanned = liveRowsOf(table);
        List<LiveRow> matched = scanned.stream().filter(row -> evaluator.matches(row.value())).toList();
        List<Map<String, Object>> items = returning == null
                ? List.of(Map.of("numRowsDeleted", (long) matched.size()))
                : returning.execute(matched.stream().map(LiveRow::value).toList());
        rows.apply(StorageBatch.deletes(matched.stream()
                .map(row -> rowKey(table.getId(), row.stored().getPrimaryKey())).toList()));
        return new QueryOutcome(items, scanned.size(), matched.size(), false);
    }

    /** Stores the rows as one change, after the version and identity counters they used. */
    private void write(StoredNosqlTable table, List<StoredNosqlRow> written) {
        Map<String, StoredNosqlRow> puts = new LinkedHashMap<>();
        for (StoredNosqlRow row : written) {
            puts.put(rowKey(table.getId(), row.getPrimaryKey()), row);
        }
        if (!puts.isEmpty()) {
            tables.put(table.getId(), table);
            rows.apply(StorageBatch.puts(puts));
        }
    }

    /** {@code path} with its RECORD fields as declared; the engine compares those names without regard to case. */
    private static List<String> declaredPath(StoredNosqlTable table, List<String> path) {
        Column column = table.column(path.getFirst());
        if (column == null || path.size() == 1) {
            return path;
        }
        List<String> declared = new ArrayList<>(path);
        ColumnType type = columnType(column);
        for (int i = 1; i < path.size() && type != null; i++) {
            String step = path.get(i);
            if ("RECORD".equals(type.base())) {
                RecordField field = type.fields().stream()
                        .filter(candidate -> candidate.name().equalsIgnoreCase(step)).findFirst().orElse(null);
                if (field == null) {
                    return declared;
                }
                declared.set(i, field.name());
                type = field.type();
            } else {
                type = "MAP".equals(type.base()) ? type.element() : null;
            }
        }
        return declared;
    }

    /**
     * The precision of the declared TIMESTAMP a column path names, which is the column itself, a RECORD field
     * or a MAP value; empty when it names anything else.
     */
    private static OptionalInt timestampPrecision(StoredNosqlTable table, List<String> path) {
        Column column = table.column(path.getFirst());
        if (column == null) {
            return OptionalInt.empty();
        }
        ColumnType type = columnType(column);
        for (String step : path.subList(1, path.size())) {
            type = switch (type.base()) {
                case "RECORD" -> type.fields().stream().filter(field -> field.name().equals(step))
                        .map(RecordField::type).findFirst().orElse(null);
                case "MAP" -> type.element();
                default -> null;
            };
            if (type == null) {
                return OptionalInt.empty();
            }
        }
        return "TIMESTAMP".equals(type.base()) ? OptionalInt.of(NosqlTimestamps.precisionOf(type.text()))
                : OptionalInt.empty();
    }

    /** PrepareStatement: checks the statement without running it; the prepared form is its text, base64-encoded. */
    public String prepare(String compartmentId, String statement) {
        require(compartmentId, "compartmentId");
        require(statement, "statement");
        Statement parsed = parseQuery(statement);
        StoredNosqlTable table = liveTable(parsed.tableName(), compartmentId);
        try {
            NosqlDml.check(table, parsed);
        } catch (NosqlSyntaxException e) {
            throw OciException.invalidParameter(e.getMessage());
        }
        return Base64.getEncoder().encodeToString(statement.getBytes(StandardCharsets.UTF_8));
    }

    /** SummarizeStatement: never fails on bad syntax, which it reports as {@code syntaxError}. */
    public Map<String, Object> summarize(String statement) {
        require(statement, "statement");
        Map<String, Object> summary = new LinkedHashMap<>();
        try {
            NosqlTokens tokens = new NosqlTokens(statement);
            Token first = tokens.peek();
            if (first.is("CREATE") || first.is("ALTER") || first.is("DROP")) {
                summarizeDdl(NosqlDdlParser.parse(statement), summary);
            } else if (first.is("UPDATE")) {
                tokens.next();
                summary.put("operation", "UPDATE");
                summary.put("tableName", tokens.identifier("a table name"));
            } else if (first.is("INSERT") || first.is("UPSERT")) {
                tokens.next();
                tokens.expect("INTO");
                summary.put("operation", "INSERT");
                summary.put("tableName", tokens.identifier("a table name"));
            } else if (first.is("DELETE")) {
                tokens.next();
                tokens.expect("FROM");
                summary.put("operation", "DELETE");
                summary.put("tableName", tokens.identifier("a table name"));
            } else {
                SelectQuery query = NosqlQueryParser.parse(statement);
                summary.put("operation", "SELECT");
                summary.put("tableName", query.tableName());
            }
        } catch (NosqlSyntaxException e) {
            summary.clear();
            summary.put("syntaxError", e.getMessage());
        }
        return summary;
    }

    private static void summarizeDdl(DdlStatement ddl, Map<String, Object> summary) {
        switch (ddl) {
            case CreateTable c -> {
                summary.put("operation", "CREATE_TABLE");
                summary.put("tableName", c.tableName());
                summary.put("isIfNotExists", c.ifNotExists());
            }
            case AlterTable a -> {
                summary.put("operation", "ALTER_TABLE");
                summary.put("tableName", a.tableName());
            }
            case DropTable d -> {
                summary.put("operation", "DROP_TABLE");
                summary.put("tableName", d.tableName());
                summary.put("isIfExists", d.ifExists());
            }
            case CreateIndex c -> {
                summary.put("operation", "CREATE_INDEX");
                summary.put("tableName", c.tableName());
                summary.put("indexName", c.indexName());
                summary.put("isIfNotExists", c.ifNotExists());
            }
            case DropIndex d -> {
                summary.put("operation", "DROP_INDEX");
                summary.put("tableName", d.tableName());
                summary.put("indexName", d.indexName());
                summary.put("isIfExists", d.ifExists());
            }
        }
    }

    // ── Work requests ──────────────────────────────────────────────────────────

    /** DeleteWorkRequest cancels; every emulated work request is already finished. */
    public void cancelWorkRequest(String workRequestId) {
        StoredWorkRequest wr = workRequests.get(WR_SERVICE, workRequestId);
        if (wr.getTimeFinished() != null) {
            throw OciException.conflict("Work request " + workRequestId + " has already finished with status "
                    + wr.getStatus() + " and cannot be canceled");
        }
    }

    // ── CompartmentUsage, Resettable ───────────────────────────────────────────

    @Override
    public List<String> resourcesIn(String tenancyId, String compartmentId) {
        return CompartmentUsage.live(tables, tenancyId, compartmentId, StoredNosqlTable::getCompartmentId,
                StoredNosqlTable::getLifecycleState, t -> "nosql table " + t.getId()).toList();
    }

    @Override
    public synchronized void clear() {
        tables.clear();
        rows.clear();
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private WorkRequestOutcome outcome(String operationType, StoredNosqlTable table, String action) {
        String wr = workRequests.succeeded(WR_SERVICE, operationType, table.getCompartmentId(),
                List.of(WorkRequestService.resource(ENTITY_TABLE, action, table.getId(),
                        API + "/tables/" + table.getId())));
        return new WorkRequestOutcome(wr, table.getId());
    }

    /**
     * A deep copy of a stored table. Every schema, index, limit, tag or state change works on a
     * copy and stores it only once every check has passed, so a rejected request leaves the
     * stored table as it was, and a reader outside the lock (GetTable and its wire mapping) keeps a
     * table object that no writer changes under it. GetRow and Query read rows under the lock, so
     * they never see part of a WriteMultiple or a row it rolls back. PutRow advances the
     * {@code identityNext} and {@code versionSequence} counters in place, under the lock: they
     * are scalars that no reader maps to the wire.
     */
    private static StoredNosqlTable copyOf(StoredNosqlTable table) {
        return MAPPER.convertValue(table, StoredNosqlTable.class);
    }

    private void touch(StoredNosqlTable table) {
        table.setTimeUpdated(clock.instant().toString());
        table.setEtag(Etags.newEtag());
        tables.put(table.getId(), table);
    }

    private static DdlStatement parseDdl(String ddl) {
        try {
            return NosqlDdlParser.parse(ddl);
        } catch (NosqlSyntaxException e) {
            throw OciException.invalidParameter("Invalid DDL statement: " + e.getMessage());
        }
    }

    private static Statement parseQuery(String statement) {
        try {
            return NosqlQueryParser.parseStatement(statement);
        } catch (NosqlSyntaxException e) {
            throw OciException.invalidParameter("Invalid query statement: " + e.getMessage());
        }
    }

    private static String decodePrepared(String statement) {
        try {
            return new String(Base64.getDecoder().decode(statement), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw OciException.invalidParameter("statement is not a prepared statement: " + e.getMessage());
        }
    }

    private static Column column(ColumnDef def) {
        Column column = new Column();
        column.setName(def.name());
        column.setType(def.type());
        column.setBaseType(def.baseType());
        column.setNullable(def.nullable());
        column.setDefaultValue(def.defaultValue());
        column.setAsUuid(def.asUuid());
        column.setUuidGenerated(def.uuidGenerated());
        if (def.defaultValue() != null) {
            try {
                coerce(column, defaultValue(column));
            } catch (OciException e) {
                throw OciException.invalidParameter("Invalid DEFAULT for column " + def.name() + ": "
                        + e.getMessage());
            }
        }
        return column;
    }

    private static Object defaultValue(Column column) {
        String text = column.getDefaultValue();
        if (text == null) {
            return null;
        }
        try {
            return switch (column.getBaseType()) {
                case "INTEGER" -> Integer.parseInt(text);
                case "LONG" -> Long.parseLong(text);
                case "FLOAT", "DOUBLE" -> Double.parseDouble(text);
                case "NUMBER" -> new BigDecimal(text);
                case "BOOLEAN" -> Boolean.parseBoolean(text);
                case "TIMESTAMP" -> NosqlTimestamps.toPrecision(text, NosqlTimestamps.precisionOf(column.getType()));
                default -> text;
            };
        } catch (NumberFormatException e) {
            throw OciException.invalidParameter("DEFAULT " + text + " is not a valid " + column.getType());
        }
    }

    private static Object narrowIdentity(Column column, long value) {
        return switch (column.getBaseType()) {
            case "INTEGER" -> {
                if (value > Integer.MAX_VALUE || value < Integer.MIN_VALUE) {
                    throw OciException.invalidParameter("Identity column " + column.getName()
                            + " has run out of INTEGER values");
                }
                yield (int) value;
            }
            default -> value;
        };
    }

    /**
     * Validates {@code raw} against the full column type and returns the value to store: ARRAY,
     * MAP and RECORD members are checked against their declared types, and an ENUM value against
     * its symbols. A TIMESTAMP(p) is rounded to {@code p} fractional digits.
     */
    static Object coerce(Column column, Object raw) {
        Object value = coerce(column.getName(), columnType(column), raw);
        if (column.isAsUuid() && value instanceof String s) {
            try {
                UUID.fromString(s);
            } catch (IllegalArgumentException e) {
                throw OciException.invalidParameter("Column " + column.getName()
                        + " is a UUID column and " + s + " is not a UUID");
            }
        }
        return value;
    }

    static ColumnType columnType(Column column) {
        try {
            return NosqlDdlParser.parseType(column.getType());
        } catch (NosqlSyntaxException e) {
            throw new IllegalStateException("Column " + column.getName() + " has an unreadable type "
                    + column.getType(), e);
        }
    }

    /** {@code path} names the value in messages: the column, then {@code [i]} or {@code .field} steps. */
    private static Object coerce(String path, ColumnType type, Object raw) {
        return switch (type.base()) {
            case "INTEGER" -> {
                long value = integral(path, type, raw);
                if (value > Integer.MAX_VALUE || value < Integer.MIN_VALUE) {
                    throw typeMismatch(path, type, raw);
                }
                yield (int) value;
            }
            case "LONG" -> integral(path, type, raw);
            case "FLOAT", "DOUBLE" -> {
                if (!(raw instanceof Number n)) {
                    throw typeMismatch(path, type, raw);
                }
                yield n.doubleValue();
            }
            case "NUMBER" -> {
                if (!(raw instanceof Number)) {
                    throw typeMismatch(path, type, raw);
                }
                yield raw;
            }
            case "BOOLEAN" -> {
                if (!(raw instanceof Boolean)) {
                    throw typeMismatch(path, type, raw);
                }
                yield raw;
            }
            case "STRING", "BINARY" -> {
                if (!(raw instanceof String s)) {
                    throw typeMismatch(path, type, raw);
                }
                yield s;
            }
            case "ENUM" -> {
                if (!(raw instanceof String s) || !type.symbols().contains(s)) {
                    throw typeMismatch(path, type, raw);
                }
                yield s;
            }
            case "TIMESTAMP" -> {
                if (!(raw instanceof String s) || NosqlTimestamps.parse(s).isEmpty()) {
                    throw typeMismatch(path, type, raw);
                }
                yield NosqlTimestamps.toPrecision(s, NosqlTimestamps.precisionOf(type.text()));
            }
            case "ARRAY" -> {
                if (!(raw instanceof List<?> list)) {
                    throw typeMismatch(path, type, raw);
                }
                List<Object> items = new ArrayList<>();
                for (int i = 0; i < list.size(); i++) {
                    items.add(member(path + "[" + i + "]", type.element(), list.get(i)));
                }
                yield items;
            }
            case "MAP" -> {
                if (!(raw instanceof Map<?, ?> map)) {
                    throw typeMismatch(path, type, raw);
                }
                Map<String, Object> entries = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    String key = String.valueOf(entry.getKey());
                    entries.put(key, member(path + "." + key, type.element(), entry.getValue()));
                }
                yield entries;
            }
            case "RECORD" -> {
                if (!(raw instanceof Map<?, ?> map)) {
                    throw typeMismatch(path, type, raw);
                }
                yield record(path, type, map);
            }
            default -> raw;
        };
    }

    /** An ARRAY item or MAP value: only a JSON item type admits null. */
    private static Object member(String path, ColumnType type, Object raw) {
        if (raw == null) {
            if (!"JSON".equals(type.base())) {
                throw typeMismatch(path, type, null);
            }
            return null;
        }
        return coerce(path, type, raw);
    }

    /** A RECORD value has every declared field, in declared order; an absent field is null. */
    private static Map<String, Object> record(String path, ColumnType type, Map<?, ?> raw) {
        Map<String, Object> given = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            String name = String.valueOf(entry.getKey());
            RecordField field = type.fields().stream().filter(f -> f.name().equalsIgnoreCase(name))
                    .findFirst()
                    .orElseThrow(() -> OciException.invalidParameter("Column " + path + " is " + type.text()
                            + " and has no field " + name));
            given.put(field.name(), entry.getValue());
        }
        Map<String, Object> record = new LinkedHashMap<>();
        for (RecordField field : type.fields()) {
            Object value = given.get(field.name());
            record.put(field.name(), value == null ? null : coerce(path + "." + field.name(), field.type(), value));
        }
        return record;
    }

    private static long integral(String path, ColumnType type, Object raw) {
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof BigInteger big && big.bitLength() < 64) {
            return big.longValue();
        }
        if (raw instanceof Number n) {
            BigDecimal decimal = new BigDecimal(n.toString());
            if (decimal.stripTrailingZeros().scale() <= 0) {
                try {
                    return decimal.longValueExact();
                } catch (ArithmeticException e) {
                    throw typeMismatch(path, type, raw);
                }
            }
        }
        throw typeMismatch(path, type, raw);
    }

    private static OciException typeMismatch(Column column, Object raw) {
        return OciException.invalidParameter("Column " + column.getName() + " is " + column.getType()
                + " and cannot hold " + raw);
    }

    private static OciException typeMismatch(String path, ColumnType type, Object raw) {
        return OciException.invalidParameter("Column " + path + " is " + type.text() + " and cannot hold " + raw);
    }

    /** Parses GetRow/DeleteRow {@code key} values, each {@code column:value}, into typed key values. */
    private static Map<String, Object> parseKey(StoredNosqlTable table, List<String> key) {
        if (key == null || key.isEmpty()) {
            throw OciException.missingParameter("key is required");
        }
        Map<String, Object> values = new LinkedHashMap<>();
        for (String part : key) {
            int colon = part.indexOf(':');
            if (colon <= 0) {
                throw OciException.invalidParameter("key must be column:value, got " + part);
            }
            String name = part.substring(0, colon);
            String text = part.substring(colon + 1);
            Column column = table.column(name);
            if (column == null || table.getPrimaryKey().stream().noneMatch(k -> k.equalsIgnoreCase(name))) {
                throw OciException.invalidParameter(name + " is not a primary key column of table "
                        + table.getName());
            }
            values.put(column.getName(), keyValue(column, text));
        }
        return values;
    }

    /** Checks typed key values: every one names a primary key column and holds that column's type. */
    private static Map<String, Object> typedKey(StoredNosqlTable table, Map<String, Object> key) {
        if (key == null || key.isEmpty()) {
            throw OciException.missingParameter("key is required");
        }
        Map<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : key.entrySet()) {
            String name = entry.getKey();
            Column column = table.column(name);
            if (column == null || table.getPrimaryKey().stream().noneMatch(k -> k.equalsIgnoreCase(name))) {
                throw OciException.invalidParameter(name + " is not a primary key column of table "
                        + table.getName());
            }
            if (entry.getValue() == null) {
                throw OciException.invalidParameter("The primary key column " + name + " has no value");
            }
            values.put(column.getName(), coerce(column, entry.getValue()));
        }
        return values;
    }

    private static Object keyValue(Column column, String text) {
        try {
            return switch (column.getBaseType()) {
                case "INTEGER" -> Integer.parseInt(text);
                case "LONG" -> Long.parseLong(text);
                case "FLOAT", "DOUBLE" -> Double.parseDouble(text);
                case "NUMBER" -> new BigDecimal(text);
                case "BOOLEAN" -> {
                    if (!"true".equalsIgnoreCase(text) && !"false".equalsIgnoreCase(text)) {
                        throw typeMismatch(column, text);
                    }
                    yield Boolean.parseBoolean(text);
                }
                case "TIMESTAMP" -> {
                    if (NosqlTimestamps.parse(text).isEmpty()) {
                        throw typeMismatch(column, text);
                    }
                    yield text;
                }
                default -> text;
            };
        } catch (NumberFormatException e) {
            throw typeMismatch(column, text);
        }
    }

    /**
     * The primary key as a JSON array of type-normalised strings, in primary key order. A TIMESTAMP is
     * its instant in UTC at the column's precision, so every spelling of it names the same row.
     */
    private static String canonicalKey(StoredNosqlTable table, Map<String, Object> values) {
        List<String> parts = new ArrayList<>();
        for (String keyColumn : table.getPrimaryKey()) {
            Object value = values.get(keyColumn);
            if (value == null) {
                throw OciException.invalidParameter("The primary key column " + keyColumn + " has no value");
            }
            Column column = table.column(keyColumn);
            parts.add(switch (column.getBaseType()) {
                case "INTEGER", "LONG" -> Long.toString(((Number) value).longValue());
                case "FLOAT", "DOUBLE" -> Double.toString(((Number) value).doubleValue());
                case "NUMBER" -> new BigDecimal(value.toString()).stripTrailingZeros().toPlainString();
                case "TIMESTAMP" -> NosqlTimestamps.parse(value.toString())
                        .map(instant -> NosqlTimestamps.round(instant,
                                NosqlTimestamps.precisionOf(column.getType())).toString())
                        .orElseThrow(() -> typeMismatch(column, value));
                default -> String.valueOf(value);
            });
        }
        try {
            return MAPPER.writeValueAsString(parts);
        } catch (JacksonException e) {
            throw new IllegalStateException("Cannot encode a primary key of table " + table.getName(), e);
        }
    }

    private static String rowKey(String tableId, String primaryKey) {
        return tableId + "|" + primaryKey;
    }

    private StoredNosqlRow liveRow(String tableId, String primaryKey) {
        Optional<StoredNosqlRow> row = rows.get(rowKey(tableId, primaryKey));
        if (row.isEmpty() || row.get().expiredAt(clock.millis())) {
            return null;
        }
        return row.get();
    }

    /** A stored row and its value as the current schema sees it. */
    private record LiveRow(StoredNosqlRow stored, Map<String, Object> value) {
    }

    private List<Map<String, Object>> liveRows(StoredNosqlTable table) {
        return liveRowsOf(table).stream().map(LiveRow::value).toList();
    }

    private List<LiveRow> liveRowsOf(StoredNosqlTable table) {
        String prefix = table.getId() + "|";
        long now = clock.millis();
        return rows.scan(k -> k.startsWith(prefix)).stream()
                .filter(r -> !r.expiredAt(now))
                .map(r -> new LiveRow(r, project(table, r)))
                .sorted(Comparator.comparing(LiveRow::value, primaryKeyOrder(table)))
                .toList();
    }

    /** Rows come back in primary key order when a query has no ORDER BY. */
    private static Comparator<Map<String, Object>> primaryKeyOrder(StoredNosqlTable table) {
        return (a, b) -> {
            for (String key : table.getPrimaryKey()) {
                int cmp = compareKeyValues(table.column(key), a.get(key), b.get(key));
                if (cmp != 0) {
                    return cmp;
                }
            }
            return 0;
        };
    }

    private void deleteRowsOf(String tableId) {
        String prefix = tableId + "|";
        for (StoredNosqlRow row : rows.scan(k -> k.startsWith(prefix))) {
            rows.delete(rowKey(row.getTableId(), row.getPrimaryKey()));
        }
    }

    /** A row as the current schema sees it: dropped columns hidden, added ones at their default. */
    private static Map<String, Object> project(StoredNosqlTable table, StoredNosqlRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Column column : table.getColumns()) {
            out.put(column.getName(), row.getValue().containsKey(column.getName())
                    ? row.getValue().get(column.getName()) : defaultValue(column));
        }
        return out;
    }

    private static Long tableDefaultExpiry(StoredNosqlTable table, long now) {
        if (table.getTtlValue() == null || table.getTtlValue() <= 0) {
            return null;
        }
        return now + new NosqlDdlParser.Ttl(table.getTtlValue(), table.getTtlUnit()).millis();
    }

    private static String nextVersion(StoredNosqlTable table) {
        long next = table.getVersionSequence() + 1;
        table.setVersionSequence(next);
        return Base64.getEncoder().encodeToString(ByteBuffer.allocate(Long.BYTES).putLong(next).array());
    }

    /** The count {@link #nextVersion} put into a row's version; 0 when it holds none. */
    private static long versionNumber(StoredNosqlRow row) {
        if (row.getVersion() == null) {
            return 0;
        }
        try {
            byte[] version = Base64.getDecoder().decode(row.getVersion());
            return version.length == Long.BYTES ? ByteBuffer.wrap(version).getLong() : 0;
        } catch (IllegalArgumentException e) {
            LOG.debugv("Row version {0} is not base64: {1}", row.getVersion(), e.getMessage());
            return 0;
        }
    }

    private static String unquote(String value) {
        String trimmed = value.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw OciException.missingParameter(name + " is required");
        }
    }

    private static OciException tableNotFound(String tableNameOrId) {
        return OciException.notAuthorizedOrNotFound(
                "Authorization failed or requested resource not found: table " + tableNameOrId);
    }

    static Integer schemaTtlDays(StoredNosqlTable table) {
        if (table.getTtlValue() == null) {
            return 0;
        }
        return new NosqlDdlParser.Ttl(table.getTtlValue(), table.getTtlUnit()).days();
    }
}
