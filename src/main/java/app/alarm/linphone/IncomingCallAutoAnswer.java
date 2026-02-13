package app.alarm.linphone;

import io.micronaut.context.annotation.Context;
import io.micronaut.context.annotation.Value;
import io.micronaut.context.event.ApplicationEventListener;
import io.micronaut.runtime.server.event.ServerStartupEvent;

import javax.inject.Singleton;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Периодически проверяет входящие звонки и отправляет answer (автоподнятие),
 * т.к. auto_answer в linphonerc не всегда срабатывает у linphonec.
 */
@Singleton
@Context
public class IncomingCallAutoAnswer implements ApplicationEventListener<ServerStartupEvent> {

    private final LinphoneManager linphone;
    private final boolean enabled;
    private final int intervalMs;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private Thread worker;

    public IncomingCallAutoAnswer(
            LinphoneManager linphone,
            @Value("${linphone.auto-answer:true}") boolean enabled,
            @Value("${linphone.auto-answer-interval-ms:1500}") int intervalMs
    ) {
        this.linphone = linphone;
        this.enabled = enabled;
        this.intervalMs = Math.max(500, intervalMs);
    }

    @Override
    public void onApplicationEvent(ServerStartupEvent event) {
        if (!enabled) return;
        worker = new Thread(() -> {
            while (running.get()) {
                try {
                    Thread.sleep(intervalMs);
                    linphone.answerIncomingIfAny();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    // не логируем каждый тик, только при сбое
                }
            }
        }, "linphone-auto-answer");
        worker.setDaemon(true);
        worker.start();
    }
}
