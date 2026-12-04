package yb.kernel.jobs;

import com.github.kagkarlsson.scheduler.task.helper.Tasks;

import java.time.Duration;

/**
 * Feste Einstellungen des Schedulers. Nicht in tenant.json: im Betrieb gilt {@link #DEFAULT},
 * Tests setzen kürzere Intervalle.
 *
 * @param pollingInterval wie oft der Scheduler nach fälligen Jobs sucht
 * @param retryInterval   Wartezeit bis zum nächsten Versuch eines fehlgeschlagenen einmaligen Jobs
 * @param shutdownMaxWait wie lange laufende Jobs beim Stopp zu Ende laufen dürfen
 */
public record JobSettings(Duration pollingInterval, Duration retryInterval, Duration shutdownMaxWait) {

    /** db-scheduler-Defaults für Polling (10 s) und Retry (5 min), Shutdown kurz. */
    public static final JobSettings DEFAULT =
            new JobSettings(Duration.ofSeconds(10), Tasks.DEFAULT_RETRY_INTERVAL, Duration.ofSeconds(10));
}
