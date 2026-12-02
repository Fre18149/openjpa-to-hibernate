package io.github.openjpacompat;

import java.io.Serializable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.UUID;

import org.hibernate.HibernateException;
import org.hibernate.MappingException;
import org.hibernate.engine.spi.SharedSessionContractImplementor;
import org.hibernate.id.IdentifierGenerator;
import org.hibernate.service.ServiceRegistry;
import org.hibernate.type.Type;

/**
 * OpenJPA's built-in uuid generators, same formats:
 * uuid-hex / uuid-type4-hex = 32 upper-case hex chars, uuid-string / uuid-type4-string = 16 chars (raw bytes as ISO-8859-1).
 * Parameter "format" = hex | string.
 */
public class OpenJpaUuidGenerator implements IdentifierGenerator {

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private boolean hex;

    @Override
    public void configure(Type type, Properties params, ServiceRegistry serviceRegistry) throws MappingException {
        hex = !"string".equalsIgnoreCase(params.getProperty("format", "hex"));
        if (type.getReturnedClass() != String.class) {
            throw new MappingException("OpenJpaUuidGenerator needs a String id");
        }
    }

    @Override
    public Serializable generate(SharedSessionContractImplementor session, Object object) throws HibernateException {
        UUID u = UUID.randomUUID();
        byte[] b = ByteBuffer.allocate(16).putLong(u.getMostSignificantBits()).putLong(u.getLeastSignificantBits()).array();
        if (!hex) {
            return new String(b, StandardCharsets.ISO_8859_1);
        }
        char[] out = new char[32];
        for (int i = 0; i < 16; i++) {
            out[i * 2] = HEX[(b[i] >> 4) & 0xF];
            out[i * 2 + 1] = HEX[b[i] & 0xF];
        }
        return new String(out);
    }
}
