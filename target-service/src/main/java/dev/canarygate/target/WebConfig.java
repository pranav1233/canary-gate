package dev.canarygate.target;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class WebConfig {

  @Bean
  FilterRegistrationBean<FaultFilter> faultFilter(
      FaultInjector injector, @Value("${app.revision}") String revision) {
    FilterRegistrationBean<FaultFilter> registration =
        new FilterRegistrationBean<>(new FaultFilter(injector, revision));
    registration.addUrlPatterns("/*");
    registration.setOrder(1);
    return registration;
  }
}
