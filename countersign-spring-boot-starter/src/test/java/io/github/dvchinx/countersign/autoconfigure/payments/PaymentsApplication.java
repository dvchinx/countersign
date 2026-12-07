package io.github.dvchinx.countersign.autoconfigure.payments;

import org.springframework.boot.autoconfigure.AutoConfigurationPackage;
import org.springframework.context.annotation.Configuration;

/** Stands in for an application's {@code @SpringBootApplication} class whose tools use {@code @ToolPolicy}. */
@Configuration(proxyBeanMethods = false)
@AutoConfigurationPackage
public class PaymentsApplication {}
