package com.xa.mass.scenario.batchchecks;

final class BatchCheckConfigurationException extends RuntimeException {
    enum Code { INVALID_CONFIGURATION, CONFIGURATION_CONFLICT, ACTIVATION_DEPENDENCY_UNSATISFIED, STORAGE_UNAVAILABLE }
    final int status;
    final Code code;
    BatchCheckConfigurationException(int status, Code code, String operation, String message, Throwable cause) {
        super("errorCode=" + code + " operation=batchCheckConfiguration." + operation + " " + message, cause);
        this.status = status;
        this.code = code;
    }
    static BatchCheckConfigurationException unavailable(String operation, Throwable cause) {
        return new BatchCheckConfigurationException(503, Code.STORAGE_UNAVAILABLE, operation,
                "配置存储不可用或保存未确认，请重新读取核对；当前进程生效配置保持不变", cause);
    }
}
