package io.floci.oci.services.nosql.driver;

import io.floci.oci.core.common.OciException;
import io.floci.oci.services.identity.CompartmentValidator;
import io.floci.oci.services.nosql.NosqlService;
import io.floci.oci.services.nosql.NosqlService.WorkRequestOutcome;
import io.floci.oci.services.nosql.model.StoredNosqlTable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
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

    @BeforeEach
    void setUp() {
        service = mock(NosqlService.class);
        compartments = mock(CompartmentValidator.class);
        when(compartments.isKnown(COMPARTMENT)).thenReturn(true);
        handler = new NosqlDriverHandler(service, compartments);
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
        Map<String, Object> header = new LinkedHashMap<>();
        header.put(DriverProtocol.OP_CODE, DriverProtocol.OP_TABLE_REQUEST);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(DriverProtocol.STATEMENT, statement);
        Map<String, Object> request = new LinkedHashMap<>();
        request.put(DriverProtocol.HEADER, header);
        request.put(DriverProtocol.PAYLOAD, payload);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.writeBytes(ByteBuffer.allocate(Short.BYTES).putShort(DriverProtocol.SERIAL_VERSION).array());
        body.writeBytes(Nson.encode(request));
        return body.toByteArray();
    }
}
