package com.heimdall.core.feed;

/** A fetched feed that is not used, and why. The last good feed stays in force. */
public final class FeedRejectedException extends Exception {

    private static final long serialVersionUID = 1L;

    public FeedRejectedException(String reason) {
        super(reason);
    }
}
