package com.heimdall.core.config;

import java.io.IOException;

/**
 * A change was not saved because this server started without being able to read {@code
 * bootstrap.yml}: what it is running on is a stand-in, and writing that would replace the settings
 * still in the file.
 *
 * <p>The message is complete and written for the admin who ran the command.
 */
public final class BootstrapNotLoadedException extends IOException {

    private static final long serialVersionUID = 1L;

    public BootstrapNotLoadedException(String loadFailure, String commandLabel) {
        super("Nothing was saved, because this server started without its settings. " + loadFailure
                + " Fix the file, run /" + commandLabel + " reload, then try again.");
    }
}
