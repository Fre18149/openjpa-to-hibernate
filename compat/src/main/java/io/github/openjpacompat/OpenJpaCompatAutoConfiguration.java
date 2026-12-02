package io.github.openjpacompat;

import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * Registered through META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports,
 * so no application code has to change. All features can be switched off with idcompat.* properties.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = "org.hibernate.jpa.HibernatePersistenceProvider")
@AutoConfigureBefore(HibernateJpaAutoConfiguration.class)
public class OpenJpaCompatAutoConfiguration {

    @Bean
    public static CompatEntityManagerFactoryPostProcessor openJpaCompatEntityManagerFactoryPostProcessor(Environment env) {
        return new CompatEntityManagerFactoryPostProcessor(env);
    }

    /** Jackson: serialize Hibernate proxies/lazy collections like OpenJPA entities (incl. @Transient getters). */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {"com.fasterxml.jackson.datatype.hibernate5.Hibernate5Module", "com.fasterxml.jackson.databind.ObjectMapper"})
    static class JacksonCompatConfiguration {

        @Bean
        @ConditionalOnMissingBean(type = "com.fasterxml.jackson.datatype.hibernate5.Hibernate5Module")
        public com.fasterxml.jackson.datatype.hibernate5.Hibernate5Module openJpaCompatHibernate5Module(Environment env) {
            com.fasterxml.jackson.datatype.hibernate5.Hibernate5Module m = new com.fasterxml.jackson.datatype.hibernate5.Hibernate5Module();
            m.configure(com.fasterxml.jackson.datatype.hibernate5.Hibernate5Module.Feature.FORCE_LAZY_LOADING,
                    env.getProperty(CompatSettings.JACKSON_FORCE_LAZY, Boolean.class, Boolean.TRUE));
            m.configure(com.fasterxml.jackson.datatype.hibernate5.Hibernate5Module.Feature.USE_TRANSIENT_ANNOTATION, false);
            return m;
        }
    }
}
