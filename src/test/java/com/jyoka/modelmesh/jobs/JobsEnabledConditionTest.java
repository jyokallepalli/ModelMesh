package com.jyoka.modelmesh.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RestController;

/**
 * A scanned class that needs JobService must be switched off together with JobsConfig, or the application does not
 * start while jobs are disabled (the default). The full application context test is what finds this in Maven.
 */
class JobsEnabledConditionTest {

    @Test
    void theControllerAndTheConfigurationAreSwitchedByTheSameCondition() {
        assertThat(JobController.class.getAnnotation(RestController.class)).isNotNull();
        assertThat(JobController.class.getAnnotation(Conditional.class).value()[0]).isEqualTo(JobsEnabledCondition.class);
        assertThat(JobsConfig.class.getAnnotation(Configuration.class)).isNotNull();
        assertThat(JobsConfig.class.getAnnotation(Conditional.class).value()[0]).isEqualTo(JobsEnabledCondition.class);
    }

    @Test
    void everyOtherScannedClassInThePackageIsAlsoConditional() {
        // JobService and JobWorkers are created by JobsConfig only, so they must not be scanned components
        assertThat(JobService.class.getAnnotation(Component.class)).isNull();
        assertThat(JobWorkers.class.getAnnotation(Component.class)).isNull();
    }
}
