package io.floci.oci.services.nosql.driver;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.nosql.NosqlService;
import io.floci.oci.services.nosql.NosqlService.WorkRequestOutcome;
import io.floci.oci.services.nosql.model.StoredNosqlTable;
import io.floci.oci.testing.MutableClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NosqlDriverHandlerTest {

    private static final String COMPARTMENT = "ocid1.compartment.oc1..driverhandler";
    private static final String DDL = "CREATE TABLE t (id INTEGER, PRIMARY KEY (id))";

    private NosqlService service;
    private CompartmentValidator compartments;
    private NosqlDriverHandler handler;
    private final MutableClock clock = new MutableClock();

    @BeforeEach
    void setUp() {
        service = mock(NosqlService.class);
        compartments = mock(CompartmentValidator.class);
        when(compartments.isKnown(COMPARTMENT)).thenReturn(true);
        handler = new NosqlDriverHandler(service, compartments, clock);
    }

    @Test
    void createTableHoldsTheCompartmentAcrossTheCreate() {
        CompartmentValidator.Use use = mock(CompartmentValidator.Use.class);
        when(compartments.useInBody(COMPARTMENT)).thenReturn(use);
        when(service.createTable(eq("t"), eq(COMPARTMENT), eq(DDL), any(), any(), any(), any()))
                .thenReturn(new WorkRequestOutcome("ocid1.nosqlworkrequest.oc1..wr", "ocid1.nosqltable.oc1..t"));
        StoredNosqlTable table = new StoredNosqlTable();
        table.setId("ocid1.nosqltable.oc1..t");
        table.setName("t");
        table.setCompartmentId(COMPARTMENT);
        when(service.getTable("ocid1.nosqltable.oc1..t", COMPARTMENT)).thenReturn(table);

        Map<?, ?> response = respond(tableRequest(DDL));

        assertEquals(0, response.get(DriverProtocol.ERROR_CODE));
        InOrder order = inOrder(compartments, service, use);
        order.verify(compartments).useInBody(COMPARTMENT);
        order.verify(service).createTable(eq("t"), eq(COMPARTMENT), eq(DDL), any(), any(), any(), any());
        order.verify(use).close();
    }

    @Test
    void createTableInACompartmentDeletedMeanwhileIsResourceNotFound() {
        when(compartments.useInBody(COMPARTMENT)).thenThrow(new OciException(
                "RelatedResourceNotAuthorizedOrNotFound", "compartment gone", 400));

        Map<?, ?> response = respond(tableRequest(DDL));

        assertEquals(DriverProtocol.RESOURCE_NOT_FOUND, response.get(DriverProtocol.ERROR_CODE));
        verify(service, never()).createTable(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void excessiveNestingIsABadProtocolMessage() {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(ByteBuffer.allocate(Short.BYTES).putShort(DriverProtocol.SERIAL_VERSION).array());
        body.writeBytes(nestedArrays(100_000));

        Map<?, ?> response = respond(body.toByteArray());

        assertEquals(DriverProtocol.BAD_PROTOCOL_MESSAGE, response.get(DriverProtocol.ERROR_CODE));
        assertTrue(String.valueOf(response.get(DriverProtocol.EXCEPTION)).contains("nest deeper"));
    }

    @Test
    void writeMultipleOverTheOperationLimitIsBatchOpNumberLimitExceeded() {
        List<Object> operations = new ArrayList<>();
        for (int i = 0; i <= DriverProtocol.BATCH_OP_NUMBER_LIMIT; i++) {
            Map<String, Object> op = new LinkedHashMap<>();
            op.put(DriverProtocol.OP_CODE, DriverProtocol.OP_DELETE);
            op.put(DriverProtocol.KEY, Map.of("id", i));
            operations.add(op);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(DriverProtocol.NUM_OPERATIONS, operations.size());
        payload.put(DriverProtocol.OPERATIONS, operations);

        Map<?, ?> response = respond(request(DriverProtocol.OP_WRITE_MULTIPLE, "t", payload));

        assertEquals(DriverProtocol.BATCH_OP_NUMBER_LIMIT_EXCEEDED, response.get(DriverProtocol.ERROR_CODE));
        verify(service, never()).writeMultiple(any(), any(), any());
    }

    @Test
    void writeMultipleAcrossTwoTablesIsIllegalArgument() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put(DriverProtocol.TABLE_NAME, "a");
        first.put(DriverProtocol.OP_CODE, DriverProtocol.OP_DELETE);
        first.put(DriverProtocol.KEY, Map.of("id", 1));
        Map<String, Object> second = new LinkedHashMap<>(first);
        second.put(DriverProtocol.TABLE_NAME, "b");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(DriverProtocol.OPERATIONS, List.of(first, second));

        Map<?, ?> response = respond(request(DriverProtocol.OP_WRITE_MULTIPLE, null, payload));

        assertEquals(DriverProtocol.ILLEGAL_ARGUMENT, response.get(DriverProtocol.ERROR_CODE));
        verify(service, never()).writeMultiple(any(), any(), any());
    }

    @Test
    void tableUsagePagesOneZeroRecordPerCompletedMinute() {
        stubTable();
        clock.advance(Duration.ofMinutes(30));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(DriverProtocol.START, "2026-01-01T00:10:30");
        payload.put(DriverProtocol.END, "2026-01-01T00:20:00Z");
        payload.put(DriverProtocol.LIST_MAX_TO_READ, 4);
        payload.put(DriverProtocol.LIST_START_INDEX, 8);

        Map<?, ?> response = respond(request(DriverProtocol.OP_GET_TABLE_USAGE, "t", payload));

        assertEquals(0, response.get(DriverProtocol.ERROR_CODE));
        assertEquals("t", response.get(DriverProtocol.TABLE_NAME));
        List<?> records = assertInstanceOf(List.class, response.get(DriverProtocol.TABLE_USAGE));
        assertEquals(2, records.size());
        Map<?, ?> record = assertInstanceOf(Map.class, records.getFirst());
        assertEquals("2026-01-01T00:18:00Z", record.get(DriverProtocol.START));
        assertEquals(60, record.get(DriverProtocol.TABLE_USAGE_PERIOD));
        assertEquals(0, record.get(DriverProtocol.READ_UNITS));
        assertEquals(10, response.get(DriverProtocol.LAST_INDEX));
    }

    @Test
    void tableUsageWithoutARangeIsTheLatestCompletedMinute() {
        stubTable();
        clock.advance(Duration.ofSeconds(150));

        Map<?, ?> response = respond(request(DriverProtocol.OP_GET_TABLE_USAGE, "t", new LinkedHashMap<>()));

        List<?> records = assertInstanceOf(List.class, response.get(DriverProtocol.TABLE_USAGE));
        assertEquals(1, records.size());
        assertEquals("2026-01-01T00:01:00Z", ((Map<?, ?>) records.getFirst()).get(DriverProtocol.START));
    }

    @Test
    void usageTimeAcceptsTheDriverFormats() {
        assertEquals(Instant.parse("2026-02-03T00:00:00Z"), NosqlDriverHandler.usageTime("2026-02-03", "start"));
        assertEquals(Instant.parse("2026-02-03T04:05:06.789Z"),
                NosqlDriverHandler.usageTime("2026-02-03T04:05:06.789", "start"));
        assertEquals(Instant.parse("2026-02-03T02:05:06Z"),
                NosqlDriverHandler.usageTime("2026-02-03T04:05:06+02:00", "start"));
        DriverException e = assertThrows(DriverException.class,
                () -> NosqlDriverHandler.usageTime("yesterday", "start"));
        assertEquals(DriverProtocol.ILLEGAL_ARGUMENT, e.errorCode());
    }

    private void stubTable() {
        StoredNosqlTable table = new StoredNosqlTable();
        table.setId("ocid1.nosqltable.oc1..t");
        table.setName("t");
        table.setCompartmentId(COMPARTMENT);
        when(service.getTable("t", COMPARTMENT)).thenReturn(table);
    }

    /** {@code levels} arrays each holding the next, built without recursion. */
    static byte[] nestedArrays(int levels) {
        // Each array is a type byte, its length (count plus content) and a count of one; the
        // innermost holds a null. Written outermost first into one buffer.
        ByteBuffer buffer = ByteBuffer.allocate(levels * 9 + 1);
        for (int level = 0; level < levels; level++) {
            int contentLength = (levels - level - 1) * 9 + 1;
            buffer.put((byte) Nson.TYPE_ARRAY).putInt(contentLength + 4).putInt(1);
        }
        buffer.put((byte) Nson.TYPE_NULL);
        return buffer.array();
    }

    private Map<?, ?> respond(byte[] body) {
        byte[] response = handler.handle(body, COMPARTMENT);
        return assertInstanceOf(Map.class, new Nson.Reader(response, 0).readValue());
    }

    private static byte[] tableRequest(String statement) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(DriverProtocol.STATEMENT, statement);
        return request(DriverProtocol.OP_TABLE_REQUEST, null, payload);
    }

    private static byte[] request(int opCode, String tableName, Map<String, Object> payload) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put(DriverProtocol.OP_CODE, opCode);
        if (tableName != null) {
            header.put(DriverProtocol.TABLE_NAME, tableName);
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put(DriverProtocol.HEADER, header);
        request.put(DriverProtocol.PAYLOAD, payload);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(ByteBuffer.allocate(Short.BYTES).putShort(DriverProtocol.SERIAL_VERSION).array());
        body.writeBytes(Nson.encode(request));
        return body.toByteArray();
    }
}
