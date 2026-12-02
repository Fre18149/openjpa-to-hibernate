package io.github.openjpacompat;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import org.hibernate.Hibernate;
import org.hibernate.proxy.HibernateProxy;

/**
 * Replaces Hibernate proxies by the real entity instances, so that results behave like OpenJPA's
 * (real classes: getClass(), instanceof on subclasses, reflection and serialization work as before).
 */
public final class Unproxy {

    private Unproxy() {
    }

    @SuppressWarnings("unchecked")
    public static <T> T unproxy(T value) {
        if (value instanceof HibernateProxy) {
            return (T) Hibernate.unproxy(value);
        }
        if (value instanceof Object[]) {
            Object[] in = (Object[]) value;
            Object[] out = null;
            for (int i = 0; i < in.length; i++) {
                if (in[i] instanceof HibernateProxy) {
                    if (out == null) {
                        out = in.clone();
                    }
                    out[i] = Hibernate.unproxy(in[i]);
                }
            }
            return out == null ? value : (T) out;
        }
        return value;
    }

    /** Unproxies the elements of a result list (copy only if needed). */
    public static <T> List<T> list(List<T> in) {
        if (in == null) {
            return null;
        }
        List<T> out = null;
        for (int i = 0; i < in.size(); i++) {
            T v = in.get(i);
            T u = unproxy(v);
            if (u != v) {
                if (out == null) {
                    out = new ArrayList<T>(in);
                }
                out.set(i, u);
            }
        }
        return out == null ? in : out;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static Object result(String method, Object result) {
        if (result == null) {
            return null;
        }
        switch (method) {
            case "getResultList":
            case "list":
                return result instanceof List ? list((List) result) : result;
            case "getSingleResult":
            case "uniqueResult":
            case "getSingleResultOrNull":
                return unproxy(result);
            case "getResultStream":
            case "stream":
                return result instanceof Stream ? ((Stream) result).map(Unproxy::unproxy) : result;
            case "uniqueResultOptional":
                return result instanceof Optional ? ((Optional) result).map(Unproxy::unproxy) : result;
            default:
                return result;
        }
    }

    static boolean isCollection(Object o) {
        return o instanceof Collection;
    }
}
