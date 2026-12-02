package io.github.openjpacompat;

import javax.persistence.EntityManagerFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import org.springframework.core.env.Environment;
import org.springframework.orm.jpa.AbstractEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaDialect;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;

/**
 * Makes every JPA EntityManagerFactory in the context run on Hibernate with OpenJPA-compatible behaviour,
 * however it is defined (Spring Boot auto-configuration, a custom JpaBaseConfiguration subclass, an own
 * LocalContainerEntityManagerFactoryBean, persistence.xml):
 * <ul>
 *   <li>Hibernate vendor adapter, dialect and the translating persistence provider</li>
 *   <li>the resulting factory hands out unproxied entities (see {@link CompatProxies})</li>
 * </ul>
 */
public class CompatEntityManagerFactoryPostProcessor implements BeanPostProcessor, PriorityOrdered {

    private static final Logger LOG = LoggerFactory.getLogger(CompatEntityManagerFactoryPostProcessor.class);
    private final Environment env;

    public CompatEntityManagerFactoryPostProcessor(Environment env) {
        this.env = env;
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) throws BeansException {
        if (bean instanceof AbstractEntityManagerFactoryBean) {
            AbstractEntityManagerFactoryBean f = (AbstractEntityManagerFactoryBean) bean;
            if (!(f.getJpaVendorAdapter() instanceof HibernateJpaVendorAdapter)) {
                LOG.info("OpenJPA compat: switching EntityManagerFactory '{}' to Hibernate", beanName);
                f.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            }
            f.setPersistenceProvider(new CompatHibernatePersistenceProvider());
            f.setJpaDialect(new HibernateJpaDialect());
            f.setEntityManagerInterface(null);
        }
        return bean;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (bean instanceof EntityManagerFactory && env.getProperty(CompatSettings.UNPROXY, Boolean.class, Boolean.TRUE)) {
            return CompatProxies.wrapFactory((EntityManagerFactory) bean);
        }
        return bean;
    }
}
