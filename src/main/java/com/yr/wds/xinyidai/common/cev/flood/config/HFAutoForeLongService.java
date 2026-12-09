package com.yr.wds.xinyidai.common.cev.flood.config;

import com.nari.slsd.hydro.longterm.backend.LongHFWebService;
import com.nari.slsd.hydro.longterm.backend.unified.base.util.RSTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Supplier medium/long-term automatic forecast adapter.
 *
 * <p>The supplier long-term API is a one-shot calculation rather than a
 * service owning a timer thread. Spring therefore owns the schedule and calls
 * {@link LongHFWebService#doDefaultForecast(String)} once at every due time.</p>
 */
@Configuration
@ConditionalOnExpression("'${schedule.cronExpression:}' != '' and "
        + "('${service.auto-forecast.long.month.enabled:false}' == 'true' or "
        + "'${service.auto-forecast.long.xun.enabled:false}' == 'true' or "
        + "'${service.auto-forecast.long.day.enabled:false}' == 'true')")
public class HFAutoForeLongService {

    private static final Logger LOGGER = LoggerFactory.getLogger(HFAutoForeLongService.class);

    @Value("${service.auto-forecast.long.month.enabled:false}")
    private boolean monthEnabled;

    @Value("${service.auto-forecast.long.xun.enabled:false}")
    private boolean xunEnabled;

    @Value("${service.auto-forecast.long.day.enabled:false}")
    private boolean dayEnabled;

    /**
     * Runs at the configured time on the first day of every month.
     *
     * <p>The cron is produced by {@link ScheduleTaskLongFlood}; index 1 is the
     * monthly expression.</p>
     */
    @Scheduled(cron = "#{@scheduleTaskLongFlood.getCronExpression()[1]}")
    public void monthlyForecast() {
        if (monthEnabled) {
            executeForecast("month", RSTime.RSTimeType.RSMonth);
        }
    }

    /** Runs every day at the configured time. */
    @Scheduled(cron = "#{@scheduleTaskLongFlood.getCronExpression()[2]}")
    public void dailyForecast() {
        if (dayEnabled) {
            executeForecast("day", RSTime.RSTimeType.RSDay);
        }
    }

    /** Runs on the 1st, 11th and 21st day of every month. */
    @Scheduled(cron = "#{@scheduleTaskLongFlood.getCronExpression()[3]}")
    public void xunForecast() {
        if (xunEnabled) {
            executeForecast("xun", RSTime.RSTimeType.RSXun);
        }
    }

    /**
     * Serializes forecasts that become due at the same time, for example the
     * day, xun and month forecasts on the first day of a month.
     */
    private synchronized void executeForecast(String scheduleName, RSTime.RSTimeType rsTimeType) {
        String timeType = RSTime.RSTimeType.getTimeTypeDescription(rsTimeType);
        LOGGER.info("The {} automatic forecast starts. timeType={}", scheduleName, timeType);

        try {
            LongHFWebService service = new LongHFWebService();
            boolean success = service.doDefaultForecast(timeType);
            if (success) {
                LOGGER.info("The {} automatic forecast completed successfully.", scheduleName);
            } else {
                LOGGER.error("The {} automatic forecast failed.", scheduleName);
            }
        } catch (Exception e) {
            LOGGER.error("The " + scheduleName + " automatic forecast failed with an exception.", e);
        }
    }
}
