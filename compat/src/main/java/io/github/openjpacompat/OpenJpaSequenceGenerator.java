package io.github.openjpacompat;

import java.io.Serializable;
import java.util.Map;
import java.util.Properties;

import org.hibernate.HibernateException;
import org.hibernate.MappingException;
import org.hibernate.engine.config.spi.ConfigurationService;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.id.IdentifierGenerator;
import org.hibernate.service.ServiceRegistry;
import org.hibernate.type.Type;

/**
 * Replacement for a JPA {@code @SequenceGenerator}. Uses the DB sequence's real INCREMENT as block size,
 * so it never overlaps with OpenJPA instances running at the same time, whatever allocationSize says.
 * Parameters: sequence, schema.
 */
public class OpenJpaSequenceGenerator implements IdentifierGenerator, SharedIdSource {

    private Class<?> idType;
    private IdBlocks.Allocator allocator;

    @Override
    public void configure(Type type, Properties params, ServiceRegistry serviceRegistry) throws MappingException {
        Map<String, Object> s = serviceRegistry.getService(ConfigurationService.class).getSettings();
        idType = type.getReturnedClass();
        String sequence = params.getProperty("sequence");
        if (sequence == null || sequence.trim().isEmpty()) {
            throw new MappingException("OpenJpaSequenceGenerator needs the parameter 'sequence'");
        }
        String schema = CompatSettings.get(params, s, "schema", "hibernate.default_schema", null);
        allocator = IdBlocks.allocator(serviceRegistry, new IdBlocks.SequenceSource(sequence.trim(), schema));
    }

    @Override
    public Serializable generate(SharedSessionContractImplementor session, Object object) throws HibernateException {
        return IdBlocks.convert(allocator.next(session), idType);
    }

    @Override
    public String idSourceKey() {
        return allocator.key();
    }
}
