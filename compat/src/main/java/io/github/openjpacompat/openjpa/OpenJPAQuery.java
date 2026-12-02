package io.github.openjpacompat.openjpa;

import java.util.Calendar;
import java.util.Date;
import java.util.Map;

import javax.persistence.FlushModeType;
import javax.persistence.LockModeType;
import javax.persistence.Parameter;
import javax.persistence.TemporalType;
import javax.persistence.TypedQuery;

/** Stand-in for {@code org.apache.openjpa.persistence.OpenJPAQuery}. */
public interface OpenJPAQuery<X> extends TypedQuery<X> {

    OpenJPAEntityManager getEntityManager();

    FetchPlan getFetchPlan();

    String getQueryString();

    /** OpenJPA: whether in-memory changes are considered; Hibernate always flushes (FlushMode AUTO). No effect. */
    OpenJPAQuery<X> setIgnoreChanges(boolean ignore);

    OpenJPAQuery<X> compile();

    OpenJPAQuery<X> closeAll();

    @Override OpenJPAQuery<X> setMaxResults(int maxResult);
    @Override OpenJPAQuery<X> setFirstResult(int startPosition);
    @Override OpenJPAQuery<X> setHint(String hintName, Object value);
    @Override <T> OpenJPAQuery<X> setParameter(Parameter<T> param, T value);
    @Override OpenJPAQuery<X> setParameter(Parameter<Calendar> param, Calendar value, TemporalType temporalType);
    @Override OpenJPAQuery<X> setParameter(Parameter<Date> param, Date value, TemporalType temporalType);
    @Override OpenJPAQuery<X> setParameter(String name, Object value);
    @Override OpenJPAQuery<X> setParameter(String name, Calendar value, TemporalType temporalType);
    @Override OpenJPAQuery<X> setParameter(String name, Date value, TemporalType temporalType);
    @Override OpenJPAQuery<X> setParameter(int position, Object value);
    @Override OpenJPAQuery<X> setParameter(int position, Calendar value, TemporalType temporalType);
    @Override OpenJPAQuery<X> setParameter(int position, Date value, TemporalType temporalType);
    @Override OpenJPAQuery<X> setFlushMode(FlushModeType flushMode);
    @Override OpenJPAQuery<X> setLockMode(LockModeType lockMode);

    /** OpenJPA convenience: set several positional parameters at once (1-based). */
    OpenJPAQuery<X> setParameters(Object... params);

    OpenJPAQuery<X> setParameters(Map<?, ?> params);
}
