package io.github.openjpacompat.openjpa;

import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import javax.persistence.FlushModeType;
import javax.persistence.LockModeType;
import javax.persistence.Parameter;
import javax.persistence.Query;
import javax.persistence.TemporalType;

/** OpenJPAQuery on top of a JPA query; the fetch plan is applied as hints right before execution. */
public class OpenJpaQueryAdapter<X> implements OpenJPAQuery<X> {

    private final OpenJpaEntityManagerAdapter em;
    private final Query q;
    private final Class<?> root;
    private final FetchPlanImpl plan;

    public OpenJpaQueryAdapter(OpenJpaEntityManagerAdapter em, Query q, Class<?> root, FetchPlanImpl plan) {
        this.em = em;
        this.q = q;
        this.root = root;
        this.plan = plan;
    }

    private void applyPlan() {
        if (plan.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Object> h : plan.hints(em == null ? null : em.getTarget(), root).entrySet()) {
            q.setHint(h.getKey(), h.getValue());
        }
        if (plan.readLock() != null) {
            try {
                LockModeType current = q.getLockMode();
                if (current == null || current == LockModeType.NONE) {
                    q.setLockMode(plan.readLock());
                }
            } catch (IllegalStateException nativeOrUpdateQuery) {
                // lock modes only apply to JPQL select queries
            }
        }
    }

    @Override public OpenJPAEntityManager getEntityManager() { return em; }
    @Override public FetchPlan getFetchPlan() { return plan; }

    @Override
    public String getQueryString() {
        try {
            return q.unwrap(org.hibernate.query.Query.class).getQueryString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override public OpenJPAQuery<X> setIgnoreChanges(boolean ignore) { return this; }
    @Override public OpenJPAQuery<X> compile() { return this; }
    @Override public OpenJPAQuery<X> closeAll() { return this; }

    @Override
    @SuppressWarnings("unchecked")
    public List<X> getResultList() {
        applyPlan();
        return q.getResultList();
    }

    @Override
    @SuppressWarnings("unchecked")
    public X getSingleResult() {
        applyPlan();
        return (X) q.getSingleResult();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Stream<X> getResultStream() {
        applyPlan();
        return q.getResultStream();
    }

    @Override public int executeUpdate() { return q.executeUpdate(); }
    @Override public OpenJPAQuery<X> setMaxResults(int maxResult) { q.setMaxResults(maxResult); return this; }
    @Override public int getMaxResults() { return q.getMaxResults(); }
    @Override public OpenJPAQuery<X> setFirstResult(int startPosition) { q.setFirstResult(startPosition); return this; }
    @Override public int getFirstResult() { return q.getFirstResult(); }
    @Override public OpenJPAQuery<X> setHint(String hintName, Object value) { q.setHint(hintName, value); return this; }
    @Override public Map<String, Object> getHints() { return q.getHints(); }
    @Override public <T> OpenJPAQuery<X> setParameter(Parameter<T> param, T value) { q.setParameter(param, value); return this; }
    @Override public OpenJPAQuery<X> setParameter(Parameter<Calendar> p, Calendar v, TemporalType t) { q.setParameter(p, v, t); return this; }
    @Override public OpenJPAQuery<X> setParameter(Parameter<Date> p, Date v, TemporalType t) { q.setParameter(p, v, t); return this; }
    @Override public OpenJPAQuery<X> setParameter(String name, Object value) { q.setParameter(name, value); return this; }
    @Override public OpenJPAQuery<X> setParameter(String name, Calendar v, TemporalType t) { q.setParameter(name, v, t); return this; }
    @Override public OpenJPAQuery<X> setParameter(String name, Date v, TemporalType t) { q.setParameter(name, v, t); return this; }
    @Override public OpenJPAQuery<X> setParameter(int position, Object value) { q.setParameter(position, value); return this; }
    @Override public OpenJPAQuery<X> setParameter(int position, Calendar v, TemporalType t) { q.setParameter(position, v, t); return this; }
    @Override public OpenJPAQuery<X> setParameter(int position, Date v, TemporalType t) { q.setParameter(position, v, t); return this; }

    @Override
    public OpenJPAQuery<X> setParameters(Object... params) {
        for (int i = 0; i < params.length; i++) {
            q.setParameter(i + 1, params[i]);
        }
        return this;
    }

    @Override
    public OpenJPAQuery<X> setParameters(Map<?, ?> params) {
        for (Map.Entry<?, ?> e : params.entrySet()) {
            if (e.getKey() instanceof Number) {
                q.setParameter(((Number) e.getKey()).intValue(), e.getValue());
            } else {
                q.setParameter(String.valueOf(e.getKey()), e.getValue());
            }
        }
        return this;
    }

    @Override public Set<Parameter<?>> getParameters() { return q.getParameters(); }
    @Override public Parameter<?> getParameter(String name) { return q.getParameter(name); }
    @Override public <T> Parameter<T> getParameter(String name, Class<T> type) { return q.getParameter(name, type); }
    @Override public Parameter<?> getParameter(int position) { return q.getParameter(position); }
    @Override public <T> Parameter<T> getParameter(int position, Class<T> type) { return q.getParameter(position, type); }
    @Override public boolean isBound(Parameter<?> param) { return q.isBound(param); }
    @Override public <T> T getParameterValue(Parameter<T> param) { return q.getParameterValue(param); }
    @Override public Object getParameterValue(String name) { return q.getParameterValue(name); }
    @Override public Object getParameterValue(int position) { return q.getParameterValue(position); }
    @Override public OpenJPAQuery<X> setFlushMode(FlushModeType flushMode) { q.setFlushMode(flushMode); return this; }
    @Override public FlushModeType getFlushMode() { return q.getFlushMode(); }
    @Override public OpenJPAQuery<X> setLockMode(LockModeType lockMode) { q.setLockMode(lockMode); return this; }
    @Override public LockModeType getLockMode() { return q.getLockMode(); }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T unwrap(Class<T> cls) {
        if (cls.isInstance(this)) {
            return (T) this;
        }
        return q.unwrap(cls);
    }
}
