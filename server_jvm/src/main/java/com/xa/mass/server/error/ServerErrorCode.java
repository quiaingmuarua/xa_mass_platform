package com.xa.mass.server.error;

public enum ServerErrorCode {
    INVALID_WORKER_CONNECTION_CONTROL(15012, "Worker connection control request is invalid or unsupported"),
    WORKER_CONNECTION_CONTROL_CONFLICT(15013, "Worker connection control changed or request identity conflicts"),
    WORKER_CONNECTION_CONTROL_UNAVAILABLE(15014, "Worker connection control or disconnect is unavailable; reconcile the original request before retrying"),
    INVALID_USER_REQUEST(18001, "User directory request is invalid"),
    INVALID_CREDIT_REQUEST(18002, "Credit request is invalid"),
    CREDIT_ACCOUNT_NOT_FOUND(18003, "Credit user or account was not found"),
    CREDIT_BALANCE_INSUFFICIENT(18004, "Credit balance is insufficient"),
    CREDIT_ADJUSTMENT_CONFLICT(18005, "Credit requestId has different content or operator"),
    CREDIT_BALANCE_LIMIT(18006, "Credit safe-integer limit would be exceeded"),
    CREDIT_UNAVAILABLE(18007, "Credit storage is unavailable; reconcile the original requestId before retrying"),
    UNAUTHENTICATED(18008, "Access key is missing or invalid"),
    USER_DIRECTORY_CONFLICT(18009, "User directory is read-only or changed outside this Server; restart to load external edits"),
    USER_DIRECTORY_UNAVAILABLE(18010, "User directory storage is unavailable; reload the directory before retrying"),
    INVALID_PROJECT_REQUEST(18011, "Project directory request is invalid"),
    PROJECT_DIRECTORY_CONFLICT(18012, "Project directory is read-only, Project is managed by a Scenario module, or Project ID already exists"),
    PROJECT_DIRECTORY_UNAVAILABLE(18013, "Project directory storage is unavailable; reload the directory before retrying"),
    PROJECT_HAS_GRANTS(18014, "Remove explicit user grants before deleting this Project"),
    PROJECT_HAS_TASKS(18015, "Close or reclaim remaining Tasks before deleting this Project"),
    WORKER_GROUP_DECLARED(18016, "Remove any Project bindings, dynamic Pool bindings and startup declarations that reference this WorkerGroup before deleting it"),
    INVALID_POOL_REQUEST(18017, "Pool directory request is invalid"),
    POOL_DIRECTORY_CONFLICT(18018, "Pool directory is read-only, Pool is startup-configured, or Pool/function name already exists"),
    POOL_DIRECTORY_UNAVAILABLE(18019, "Pool directory storage is unavailable; reload before retrying"),
    POOL_IN_USE(18020, "Remove Project bindings and active Tasks before deleting this Pool"),
    USER_ID_UNAVAILABLE(18021, "User ID unavailable for member creation"),
    WORKER_GROUP_GRANTS_REQUIRED(18022, "Change Worker grants using PUT /api/v1/users/{userId}/worker-groups"),
    ENROLLMENT_NOT_FOUND(18024, "Enrollment request or Project is unavailable"),
    ENROLLMENT_CONFLICT(18025, "Enrollment approval changed or was already claimed"),
    ENROLLMENT_LIMIT(18026, "Enrollment request limit exceeded"),
    ALREADY_IN_PROJECT(18027, "Already a member of this Project"),
    EXISTING_CUSTOMER(18028, "An existing customer cannot be reassigned"),
    EXISTING_USAGE(18029, "Previous service activity requires account restoration"),
    EXISTING_GRANT(18030, "The account retains model grants"),
    MEMBER_GRANTS_CONFLICT(18031, "Remove the account from member-permission-grants-json and reload before changing its role"),
    HTTP_ORIGIN_DENIED(18023, "Request origin is not allowed by this deployment"),
    STREAM_CALL_CONFLICT(12016, "Streaming call ID is already active"),
    STREAM_CAPACITY_EXCEEDED(12017, "Streaming call capacity is exhausted"),
    TASK_ACCESS_DENIED(12013, "Task access is denied"),
    TASK_RESULTS_ARCHIVED(12014, "Task inputs and results have moved to the explicit history API"),
    TASK_CLEANUP_IN_PROGRESS(12015, "Task cleanup is in progress"),
    KERNEL_REJECTED_CONFLICT(
            11005,
            "Kernel control request conflicts with current state"
    ),
    INVALID_TASK_DATA_REQUEST(
            12001,
            "Task data request is invalid"
    ),
    TASK_NOT_FOUND(
            12002,
            "Task was not found"
    ),
    TASK_DATA_UNAVAILABLE(
            12003,
            "Task Owner is unavailable"
    ),
    TASK_CALL_NOT_REGISTERED(
            12005,
            "Project Task Call is not provisioned"
    ),
    TASK_CALL_REGISTRATION_CONFLICT(
            12006,
            "Project Task Call provisioning conflicts with current state"
    ),
    TASK_CALL_REGISTRATION_UNAVAILABLE(
            12007,
            "Project Task Call provisioning is unavailable"
    ),
    TASK_OPERATION_NOT_SUPPORTED(
            12008,
            "Task does not support this operation"
    ),
    TASK_STATE_CONFLICT(
            12009,
            "Task operation conflicts with current state"
    ),
    TASK_RESULTS_NOT_READY(
            12010,
            "Task results are not ready"
    ),
    TASK_WORKER_GROUP_NOT_FOUND(
            12011,
            "Task WorkerGroup was not found"
    ),
    INVALID_WORKER_DELIVERY_REQUEST(
            13001,
            "Worker Delivery request is invalid"
    ),
    WORKER_DELIVERY_UNAVAILABLE(
            13002,
            "Worker Delivery Redis is unavailable"
    ),
    INVALID_WORKER_IDENTITY_REQUEST(
            14001,
            "Worker identity request is invalid"
    ),
    WORKER_IDENTITY_NOT_FOUND(
            14003,
            "Worker identity was not found"
    ),
    WORKER_IDENTITY_CONFLICT(
            14004,
            "Worker identity conflicts with current state"
    ),
    WORKER_IDENTITY_UNAVAILABLE(
            14005,
            "Worker identity service is unavailable"
    ),
    INVALID_WORKER_BINDING_REQUEST(
            14101,
            "Worker binding request is invalid"
    ),
    WORKER_BINDING_NOT_FOUND(
            14102,
            "Worker binding was not found"
    ),
    WORKER_BINDING_CONFLICT(
            14103,
            "Worker binding conflicts with current endpoint"
    ),
    WORKER_BINDING_UNAVAILABLE(
            14104,
            "Worker binding service is unavailable"
    ),
    WORKER_ENDPOINT_UNAVAILABLE(
            14105,
            "Worker endpoint is unavailable"
    ),
    WORKER_GROUP_NOT_FOUND(
            15001,
            "WorkerGroup was not found"
    ),
    RUNTIME_VIEW_UNAVAILABLE(
            15002,
            "Runtime View is unavailable"
    ),
    RUNTIME_VIEW_FILTER_NOT_AVAILABLE(
            15003,
            "Runtime View filter is not available"
    ),
    WORKER_SCHEDULING_UNAVAILABLE(
            15004,
            "Worker scheduling control is unavailable"
    ),
    INVALID_WORKER_GROUP_REQUEST(
            15005,
            "WorkerGroup registration request is invalid"
    ),
    WORKER_GROUP_REGISTRATION_CONFLICT(
            15006,
            "WorkerGroup registration conflicts with current declaration"
    ),
    WORKER_GROUP_REGISTRATION_UNAVAILABLE(
            15007,
            "WorkerGroup registration is unavailable"
    ),
    WORKER_RESOURCE_NOT_FOUND(
            15008,
            "Worker resource was not found"
    ),
    WORKER_RESOURCE_STATE_CONFLICT(
            15009,
            "Worker resource operation conflicts with current state"
    ),
    INVALID_WORKER_RESOURCE_REQUEST(
            15010,
            "Worker resource request is invalid"
    ),
    WORKER_RESOURCE_UNAVAILABLE(
            15011,
            "Worker Resource Owner is unavailable"
    ),
    INVALID_DIRECT_CALL_REQUEST(
            17001,
            "Direct Call request is invalid"
    ),
    DIRECT_CALL_TARGET_NOT_FOUND(
            17002,
            "Direct Call target was not found"
    ),
    DIRECT_CALL_CAPACITY_EXCEEDED(
            17003,
            "Direct Call capacity is exhausted"
    ),
    DIRECT_CALL_UNAVAILABLE(
            17004,
            "Direct Call is unavailable"
    ),
    MALFORMED_REQUEST(
            19001,
            "Request body or parameters are invalid"
    );

    private final int code;
    private final String defaultMessage;

    ServerErrorCode(int code, String defaultMessage) {
        this.code = code;
        this.defaultMessage = defaultMessage;
    }

    public int code() {
        return code;
    }

    public String defaultMessage() {
        return defaultMessage;
    }
}
