package com.rentok.gateway.provider;

public class ProviderException extends RuntimeException {

    private final int status;
    private final boolean timeoutOrConnectionError;
    private final String code;

    public ProviderException(int status, boolean timeoutOrConnectionError, String code, String message) {
        super(message);
        this.status = status;
        this.timeoutOrConnectionError = timeoutOrConnectionError;
        this.code = code;
    }

    public int getStatus() {
        return status;
    }

    public boolean isTimeoutOrConnectionError() {
        return timeoutOrConnectionError;
    }

    public String getCode() {
        return code;
    }

    public boolean isBadRequest() {
        return status == 400;
    }

    public boolean isConfigError() {
        return status == 401 || status == 403 || status == 404;
    }
}
