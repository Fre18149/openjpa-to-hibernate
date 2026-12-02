package io.github.openjpacompat;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.LinkedHashSet;
import java.util.Set;

import javax.persistence.EntityManager;
import javax.persistence.EntityManagerFactory;
import javax.persistence.Query;

import org.springframework.util.ClassUtils;

import io.github.openjpacompat.openjpa.OpenJPAEntityManager;
import io.github.openjpacompat.openjpa.OpenJPAEntityManagerFactory;
import io.github.openjpacompat.openjpa.OpenJpaEntityManagerAdapter;
import io.github.openjpacompat.openjpa.OpenJpaEntityManagerFactoryAdapter;

/**
 * JDK proxies around the EntityManagerFactory / EntityManager / Query that Spring hands out:
 * <ul>
 *   <li>find(), merge() and query results return real entity instances instead of Hibernate proxies</li>
 *   <li>JPQL with JDBC-style "?" parameters is rewritten to ?1, ?2, ... (OpenJPA accepted it)</li>
 *   <li>unwrap(OpenJPAEntityManager.class) / unwrap(OpenJPAEntityManagerFactory.class) keep working</li>
 * </ul>
 * Everything else is delegated unchanged, including unwrap() to Hibernate types.
 */
public final class CompatProxies {

    /** Marker for objects created here. */
    public interface CompatProxy {
        Object compatTarget();
    }

    private CompatProxies() {
    }

    public static EntityManagerFactory wrapFactory(EntityManagerFactory target) {
        if (target instanceof CompatProxy) {
            return target;
        }
        return (EntityManagerFactory) create(target, new FactoryHandler(target));
    }

    public static EntityManager wrapEntityManager(EntityManager target) {
        if (target instanceof CompatProxy) {
            return target;
        }
        return (EntityManager) create(target, new EntityManagerHandler(target));
    }

    static Object wrapQuery(Object target) {
        if (target instanceof CompatProxy || !(target instanceof Query)) {
            return target;
        }
        return create(target, new QueryHandler(target));
    }

    private static Object create(Object target, InvocationHandler h) {
        ClassLoader cl = CompatProxies.class.getClassLoader();
        Set<Class<?>> ifcs = new LinkedHashSet<Class<?>>();
        for (Class<?> ifc : ClassUtils.getAllInterfacesForClassAsSet(target.getClass())) {
            if (Modifier.isPublic(ifc.getModifiers()) && ClassUtils.isVisible(ifc, cl)) {
                ifcs.add(ifc);
            }
        }
        ifcs.add(CompatProxy.class);
        return Proxy.newProxyInstance(cl, ifcs.toArray(new Class<?>[0]), h);
    }

    private abstract static class Base implements InvocationHandler {
        final Object target;

        Base(Object target) {
            this.target = target;
        }

        Object call(Method m, Object[] args) throws Throwable {
            try {
                return m.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getTargetException();
            }
        }

        /** Handles Object methods and the marker; returns NONE if not handled. */
        Object common(Object proxy, Method m, Object[] args) {
            String n = m.getName();
            if (n.equals("compatTarget") && m.getParameterCount() == 0) {
                return target;
            }
            if (n.equals("equals") && m.getParameterCount() == 1) {
                Object o = args[0];
                return proxy == o || (o instanceof CompatProxy && ((CompatProxy) o).compatTarget() == target);
            }
            if (n.equals("hashCode") && m.getParameterCount() == 0) {
                return System.identityHashCode(target);
            }
            if (n.equals("toString") && m.getParameterCount() == 0) {
                return "OpenJpaCompat[" + target + "]";
            }
            return NONE;
        }
    }

    private static final Object NONE = new Object();

    private static final class FactoryHandler extends Base {
        private volatile EntityManagerFactory nativeWrapped;

        FactoryHandler(Object target) {
            super(target);
        }

        @Override
        public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
            Object c = common(proxy, m, args);
            if (c != NONE) {
                return c;
            }
            String n = m.getName();
            if (n.equals("unwrap") && args != null && args.length == 1 && args[0] instanceof Class
                    && ((Class<?>) args[0]).isAssignableFrom(OpenJpaEntityManagerFactoryAdapter.class)
                    && OpenJPAEntityManagerFactory.class.isAssignableFrom((Class<?>) args[0])) {
                return new OpenJpaEntityManagerFactoryAdapter((EntityManagerFactory) proxy);
            }
            Object r = call(m, args);
            if (r == target) {
                return proxy;
            }
            if ((n.equals("createEntityManager") || n.equals("createNativeEntityManager")) && r instanceof EntityManager) {
                return wrapEntityManager((EntityManager) r);
            }
            if (n.equals("getNativeEntityManagerFactory") && r instanceof EntityManagerFactory) {
                if (nativeWrapped == null) {
                    nativeWrapped = wrapFactory((EntityManagerFactory) r);
                }
                return nativeWrapped;
            }
            return r;
        }
    }

    private static final class EntityManagerHandler extends Base {
        EntityManagerHandler(Object target) {
            super(target);
        }

        @Override
        public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
            Object c = common(proxy, m, args);
            if (c != NONE) {
                return c;
            }
            String n = m.getName();
            if (n.equals("unwrap") && args != null && args.length == 1 && args[0] instanceof Class
                    && OpenJPAEntityManager.class.isAssignableFrom((Class<?>) args[0])) {
                return new OpenJpaEntityManagerAdapter((EntityManager) proxy);
            }
            if (n.startsWith("create") && n.endsWith("Query") && !n.contains("Native") && args != null && args.length >= 1
                    && args[0] instanceof String && n.equals("createQuery")) {
                args = args.clone();
                args[0] = JpqlCompat.rewritePositional((String) args[0]);
            }
            Object r = call(m, args);
            if (r == target) {
                return proxy;
            }
            switch (n) {
                case "find":
                case "merge":
                case "get":
                    return Unproxy.unproxy(r);
                case "createQuery":
                case "createNamedQuery":
                case "createNativeQuery":
                case "createSQLQuery":
                case "getNamedQuery":
                case "createStoredProcedureQuery":
                case "createNamedStoredProcedureQuery":
                    return wrapQuery(r);
                default:
                    return r;
            }
        }
    }

    private static final class QueryHandler extends Base {
        QueryHandler(Object target) {
            super(target);
        }

        @Override
        public Object invoke(Object proxy, Method m, Object[] args) throws Throwable {
            Object c = common(proxy, m, args);
            if (c != NONE) {
                return c;
            }
            Object r = call(m, args);
            if (r == target) {
                return proxy;
            }
            return Unproxy.result(m.getName(), r);
        }
    }
}
