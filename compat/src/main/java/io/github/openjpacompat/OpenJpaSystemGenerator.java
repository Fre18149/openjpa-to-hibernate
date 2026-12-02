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
 * Replacement for OpenJPA's "system" sequence (openjpa.Sequence), used for every id that OpenJPA generated
 * with {@code @GeneratedValue} / {@code AUTO} (and SEQUENCE/TABLE without a named generator).
 * <ul>
 *   <li>table (default): OPENJPA_SEQUENCE_TABLE(ID=0, SEQUENCE_VALUE), blocks of 50</li>
 *   <li>class-table: OPENJPA_SEQUENCES_TABLE, one row per entity class</li>
 *   <li>native: a DB sequence (default OPENJPA_SEQUENCE)</li>
 *   <li>time: OpenJPA TimeSeededSeq</li>
 * </ul>
 * The type and its options come from the translated openjpa.Sequence property (idcompat.system.*).
 * The id is assigned inside persist(), as with OpenJPA, so "persist early to get the id" keeps working.
 */
public class OpenJpaSystemGenerator implements IdentifierGenerator, SharedIdSource {

    private Class<?> idType;
    private IdBlocks.Allocator allocator;
    private boolean time;

    @Override
    public void configure(Type type, Properties params, ServiceRegistry serviceRegistry) throws MappingException {
        Map<String, Object> s = serviceRegistry.getService(ConfigurationService.class).getSettings();
        idType = type.getReturnedClass();
        String kind = CompatSettings.get(s, CompatSettings.SYSTEM_TYPE, "table");
        String schema = CompatSettings.get(s, CompatSettings.SYSTEM + "schema", CompatSettings.get(s, "hibernate.default_schema", null));
        int allocate = Integer.parseInt(CompatSettings.get(s, CompatSettings.SYSTEM + "allocate", "50"));
        long initial = Long.parseLong(CompatSettings.get(s, CompatSettings.SYSTEM + "initial-value", "1"));
        switch (kind) {
            case "table":
                allocator = IdBlocks.allocator(serviceRegistry, new IdBlocks.TableSource(
                        IdBlocks.qualify(schema, CompatSettings.get(s, CompatSettings.SYSTEM + "table", "OPENJPA_SEQUENCE_TABLE")),
                        CompatSettings.get(s, CompatSettings.SYSTEM + "pk-column", "ID"),
                        CompatSettings.get(s, CompatSettings.SYSTEM + "value-column", "SEQUENCE_VALUE"),
                        CompatSettings.get(s, CompatSettings.SYSTEM + "pk-value", "0"), allocate, initial));
                break;
            case "class-table": {
                boolean aliases = Boolean.parseBoolean(CompatSettings.get(s, CompatSettings.SYSTEM + "use-aliases", "false"));
                String pk = aliases ? params.getProperty(IdentifierGenerator.JPA_ENTITY_NAME) : params.getProperty(IdentifierGenerator.ENTITY_NAME);
                allocator = IdBlocks.allocator(serviceRegistry, new IdBlocks.TableSource(
                        IdBlocks.qualify(schema, CompatSettings.get(s, CompatSettings.SYSTEM + "table", "OPENJPA_SEQUENCES_TABLE")),
                        CompatSettings.get(s, CompatSettings.SYSTEM + "pk-column", "ID"),
                        CompatSettings.get(s, CompatSettings.SYSTEM + "value-column", "SEQUENCE_VALUE"),
                        pk, allocate, initial));
                break;
            }
            case "native":
                allocator = IdBlocks.allocator(serviceRegistry, new IdBlocks.SequenceSource(
                        CompatSettings.get(s, CompatSettings.SYSTEM + "sequence", "OPENJPA_SEQUENCE"), schema));
                break;
            case "time":
                time = true;
                break;
            default:
                throw new MappingException("Unsupported " + CompatSettings.SYSTEM_TYPE + "=" + kind);
        }
    }

    @Override
    public Serializable generate(SharedSessionContractImplementor session, Object object) throws HibernateException {
        long id = time ? IdBlocks.TimeSource.next() : allocator.next(session);
        return IdBlocks.convert(id, idType);
    }

    @Override
    public String idSourceKey() {
        return time ? "time" : allocator.key();
    }
}
