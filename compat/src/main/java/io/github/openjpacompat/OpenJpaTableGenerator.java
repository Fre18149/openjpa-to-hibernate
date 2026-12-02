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
 * Replacement for a JPA {@code @TableGenerator} as OpenJPA executed it (ValueTableJDBCSeq):
 * the stored value is the first id of the next free block. Parameters (from the rewritten annotation):
 * table, schema, pk-column, value-column, pk-value, allocate, initial-value.
 */
public class OpenJpaTableGenerator implements IdentifierGenerator, SharedIdSource {

    private Class<?> idType;
    private IdBlocks.Allocator allocator;

    @Override
    public void configure(Type type, Properties params, ServiceRegistry serviceRegistry) throws MappingException {
        Map<String, Object> s = serviceRegistry.getService(ConfigurationService.class).getSettings();
        idType = type.getReturnedClass();
        String schema = CompatSettings.get(params, s, "schema", "hibernate.default_schema", null);
        allocator = IdBlocks.allocator(serviceRegistry, new IdBlocks.TableSource(
                IdBlocks.qualify(schema, params.getProperty("table", "OPENJPA_SEQUENCES_TABLE")),
                params.getProperty("pk-column", "ID"),
                params.getProperty("value-column", "SEQUENCE_VALUE"),
                params.getProperty("pk-value", params.getProperty(IdentifierGenerator.GENERATOR_NAME, "DEFAULT")),
                Integer.parseInt(params.getProperty("allocate", "50")),
                Long.parseLong(params.getProperty("initial-value", "1"))));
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
