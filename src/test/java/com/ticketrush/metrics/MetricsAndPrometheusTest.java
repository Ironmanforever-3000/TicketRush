package com.ticketrush.metrics;

import com.ticketrush.AbstractIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class MetricsAndPrometheusTest extends AbstractIntegrationTest {

    @Autowired SeatsSoldGauge seatsSoldGauge;
    @Autowired MeterRegistry meterRegistry;

    @Test
    void seatsSoldGaugeReflectsDurableDatabaseConfirmedBookings() throws Exception {
        seatsSoldGauge.refresh();
        double before = meterRegistry.get("ticketrush.booking.seats_sold").gauge().value();

        Fixture f = bookedShow(2);
        seatsSoldGauge.refresh();
        double afterConfirmed = meterRegistry.get("ticketrush.booking.seats_sold").gauge().value();
        assertThat(afterConfirmed).isEqualTo(before + 2.0);

        // Fresh gauge reading against same DB (simulates Pod restart recovering durable count)
        MeterRegistry freshRegistry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        new SeatsSoldGauge(jdbc, freshRegistry);
        assertThat(freshRegistry.get("ticketrush.booking.seats_sold").gauge().value()).isEqualTo(afterConfirmed);

        // Unauthenticated /actuator/prometheus on API port must never be publicly accessible
        mvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isUnauthorized());
    }
}
