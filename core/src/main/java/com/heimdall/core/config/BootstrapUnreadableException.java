package com.heimdall.core.config;

/**
 * {@code bootstrap.yml} exists, but nothing can be read from it: it cannot be opened, it is not
 * valid YAML, it is empty, or it holds something other than settings.
 *
 * <p>Kept apart from "there is no file", which is an ordinary fresh install. The message is written
 * for the admin who has to fix the file.
 */
public final class BootstrapUnreadableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    BootstrapUnreadableException(String message, Throwable cause) {
        super(message, cause);
    }
}
