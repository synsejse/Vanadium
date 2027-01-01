package com.synsenetwork.vanadium.publication;

/** What became of a plan. */
public enum PublishResult {
    /** All its changes were published together, and everything it required was current then. */
    APPLIED,

    /** Nothing was published: {@link Plan#clear} it and plan again from what is current. */
    RETRY
}
