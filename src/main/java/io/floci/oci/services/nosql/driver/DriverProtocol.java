package io.floci.oci.services.nosql.driver;

/**
 * Constants of the Oracle NoSQL driver protocol, serial version 4. Field names are from
 * nosql-java-sdk {@code ops/serde/nson/NsonProtocol.java}; operation codes, error codes, table
 * states and capacity modes from {@code util/BinaryProtocol.java}; header names from
 * {@code util/HttpConstants.java}. nosql-go-sdk {@code nosqldb/nson_serializer.go} carries the same
 * values.
 */
final class DriverProtocol {

    static final String DATA_PATH = "/V2/nosql/data";
    static final short SERIAL_VERSION = 4;

    static final String HEADER_REQUEST_ID = "x-nosql-request-id";
    static final String HEADER_COMPARTMENT = "x-nosql-compartment-id";
    static final String OCTET_STREAM = "application/octet-stream";

    // Request structure
    static final String HEADER = "h";
    static final String PAYLOAD = "p";
    static final String OP_CODE = "o";
    static final String TABLE_NAME = "n";

    // Request fields
    static final String BIND_VARIABLES = "bv";
    static final String CONSISTENCY = "co";
    static final String CONTINUATION_KEY = "ck";
    static final String DEFINED_TAGS = "dt";
    static final String ETAG = "et";
    static final String EXACT_MATCH = "ec";
    static final String FREE_FORM_TAGS = "ff";
    static final String INDEX = "i";
    static final String INDEXES = "ix";
    static final String IS_PREPARED = "is";
    static final String KEY = "k";
    static final String LAST_INDEX = "li";
    static final String LIST_MAX_TO_READ = "lx";
    static final String LIST_START_INDEX = "ls";
    static final String NAME = "m";
    static final String NUMBER_LIMIT = "nl";
    static final String PATH = "pt";
    static final String PREPARED_QUERY = "pq";
    static final String RETURN_ROW = "rr";
    static final String STATEMENT = "st";
    static final String TABLES = "tb";
    static final String TTL = "tt";
    static final String TYPE = "y";
    static final String UPDATE_TTL = "ut";
    static final String VALUE = "l";
    static final String FIELDS = "f";
    static final String ABORT_ON_FAIL = "a";
    static final String DURABILITY = "du";
    static final String NUM_OPERATIONS = "no";
    static final String OPERATIONS = "os";
    static final String MAX_WRITE_KB = "mw";
    static final String RANGE = "rg";
    static final String RANGE_PATH = "rp";
    static final String START = "sr";
    static final String END = "en";
    static final String INCLUSIVE = "in";

    // Response fields
    static final String ERROR_CODE = "e";
    static final String EXCEPTION = "x";
    static final String SUCCESS = "ss";
    static final String COMPARTMENT_OCID = "cc";
    static final String TABLE_OCID = "to";
    static final String TABLE_STATE = "as";
    static final String TABLE_DDL = "td";
    static final String OPERATION_ID = "od";
    static final String SCHEMA_FROZEN = "sf";
    static final String LIMITS = "lm";
    static final String LIMITS_MODE = "mo";
    static final String READ_UNITS = "ru";
    static final String WRITE_UNITS = "wu";
    static final String STORAGE_GB = "sg";
    static final String CONSUMED = "c";
    static final String READ_KB = "rk";
    static final String WRITE_KB = "wk";
    static final String ROW = "r";
    static final String MODIFIED = "md";
    static final String EXPIRATION = "xp";
    static final String ROW_VERSION = "rv";
    static final String RETURN_INFO = "ri";
    static final String EXISTING_VALUE = "el";
    static final String EXISTING_VERSION = "ev";
    static final String EXISTING_MOD_TIME = "em";
    static final String GENERATED = "gn";
    static final String QUERY_RESULTS = "qr";
    static final String QUERY_OPERATION = "qo";
    static final String REACHED_LIMIT = "re";
    static final String WM_SUCCESS = "ws";
    static final String WM_FAILURE = "wf";
    static final String WM_FAIL_INDEX = "wi";
    static final String WM_FAIL_RESULT = "wr";
    static final String NUM_DELETIONS = "nd";
    static final String TABLE_USAGE = "u";
    static final String TABLE_USAGE_PERIOD = "pd";
    static final String READ_THROTTLE_COUNT = "rt";
    static final String WRITE_THROTTLE_COUNT = "wt";
    static final String STORAGE_THROTTLE_COUNT = "sl";
    static final String MAX_SHARD_USAGE_PERCENT = "ms";

    // Operation codes (BinaryProtocol.OpCode ordinals)
    static final int OP_DELETE = 0;
    static final int OP_DELETE_IF_VERSION = 1;
    static final int OP_GET = 2;
    static final int OP_PUT = 3;
    static final int OP_PUT_IF_ABSENT = 4;
    static final int OP_PUT_IF_PRESENT = 5;
    static final int OP_PUT_IF_VERSION = 6;
    static final int OP_QUERY = 7;
    static final int OP_PREPARE = 8;
    static final int OP_WRITE_MULTIPLE = 9;
    static final int OP_MULTI_DELETE = 10;
    static final int OP_GET_TABLE = 11;
    static final int OP_GET_INDEXES = 12;
    static final int OP_GET_TABLE_USAGE = 13;
    static final int OP_LIST_TABLES = 14;
    static final int OP_TABLE_REQUEST = 15;

    /** {@code PreparedStatement.OPCODE_SELECT}: "5" == PrepareCallback.QueryOperation.SELECT. */
    static final int QUERY_OPERATION_SELECT = 5;
    /** The other operations as nosql-go-sdk {@code nosqldb/request.go} numbers them. */
    static final int QUERY_OPERATION_UPDATE = 6;
    static final int QUERY_OPERATION_INSERT = 17;
    static final int QUERY_OPERATION_DELETE = 18;

    // Error codes
    static final int TABLE_NOT_FOUND = 2;
    static final int INDEX_NOT_FOUND = 3;
    static final int ILLEGAL_ARGUMENT = 4;
    static final int BATCH_OP_NUMBER_LIMIT_EXCEEDED = 7;
    static final int TABLE_EXISTS = 9;
    static final int INDEX_EXISTS = 10;
    static final int RESOURCE_NOT_FOUND = 14;
    static final int BAD_PROTOCOL_MESSAGE = 17;
    static final int OPERATION_NOT_SUPPORTED = 21;
    static final int ETAG_MISMATCH = 22;
    static final int UNSUPPORTED_PROTOCOL = 24;
    static final int UNKNOWN_ERROR = 125;

    // Limits (BinaryProtocol)
    static final int BATCH_OP_NUMBER_LIMIT = 50;
    static final int WRITE_KB_LIMIT = 2 * 1024;

    // Table states and capacity modes
    static final int STATE_ACTIVE = 0;
    static final int STATE_DROPPED = 2;
    static final int PROVISIONED = 1;
    static final int ON_DEMAND = 2;

    private DriverProtocol() {
    }
}
