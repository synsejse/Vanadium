package com.synsenetwork.vanadium.session;

import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;

/**
 * A channel with vanilla's pipeline, whose event loop the test runs. As on Netty's real event loops, a task ends before
 * the next one begins. {@link EmbeddedChannel} alone would run the waiting tasks inside each write of a task.
 */
class SerialChannel extends EmbeddedChannel {
    /** No initializer: the superclass constructor runs tasks already. */
    private boolean runningTasks;

    SerialChannel(PlayConnection connection) {
        super(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel channel) {
                connection.install(channel);
            }
        });
    }

    @Override
    public void runPendingTasks() {
        if (this.runningTasks) {
            return;
        }

        this.runningTasks = true;
        try {
            super.runPendingTasks();
        } finally {
            this.runningTasks = false;
        }
    }
}
