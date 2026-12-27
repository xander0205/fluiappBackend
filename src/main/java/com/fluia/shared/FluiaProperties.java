package com.fluia.shared;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("fluia")
public record FluiaProperties(String publicUrl, String mailFrom, boolean secureCookie, @DefaultValue("FREE") String defaultPlan,
                              @DefaultValue("12h") Duration sessionIdle, @DefaultValue("30d") Duration sessionMax,
                              boolean apiDocs) {}
