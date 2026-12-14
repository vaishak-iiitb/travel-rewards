package com.travelrewards.rewards.messaging;

import java.time.Duration;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Runs {@link DlqReplayer} once at startup and exits. Enabled by
 * {@code rewards.dlq.replay=true}; see {@code make replay-dlq}. The command
 * also disables the listeners and the web server, so this process only replays.
 */
public class DlqReplayRunner implements ApplicationRunner {

    private final DlqReplayer replayer;
    private final ConfigurableApplicationContext context;

    public DlqReplayRunner(DlqReplayer replayer, ConfigurableApplicationContext context) {
        this.replayer = replayer;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        DlqReplayer.Result result = replayer.replayAll(Duration.ofSeconds(2));
        System.out.println("DLQ replay: " + result.replayed() + " record(s) replayed " + result.byReason());
        System.exit(SpringApplication.exit(context, () -> 0));
    }
}
