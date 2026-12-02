package io.github.openjpacompat.openjpa;

import java.util.Collection;
import java.util.Set;

import javax.persistence.LockModeType;

/**
 * Stand-in for {@code org.apache.openjpa.persistence.FetchPlan}. Fields and fetch groups are applied as a
 * JPA load graph (javax.persistence.loadgraph) where the root type is known. Fetch plans only control what
 * is loaded eagerly; lazy state stays accessible (hibernate.enable_lazy_load_no_trans), so results are equal.
 */
public interface FetchPlan {

    String GROUP_DEFAULT = "default";
    String GROUP_ALL = "all";

    int getMaxFetchDepth();

    FetchPlan setMaxFetchDepth(int depth);

    int getFetchBatchSize();

    FetchPlan setFetchBatchSize(int fetchBatchSize);

    Set<String> getFetchGroups();

    FetchPlan addFetchGroup(String group);

    FetchPlan addFetchGroups(String... groups);

    FetchPlan addFetchGroups(Collection<String> groups);

    FetchPlan removeFetchGroup(String group);

    FetchPlan removeFetchGroups(String... groups);

    FetchPlan removeFetchGroups(Collection<String> groups);

    FetchPlan clearFetchGroups();

    FetchPlan resetFetchGroups();

    Set<String> getFields();

    boolean hasField(String field);

    FetchPlan addField(String field);

    FetchPlan addField(Class<?> cls, String field);

    FetchPlan addFields(String... fields);

    FetchPlan addFields(Class<?> cls, String... fields);

    FetchPlan addFields(Collection<String> fields);

    FetchPlan removeField(String field);

    FetchPlan removeField(Class<?> cls, String field);

    FetchPlan removeFields(String... fields);

    FetchPlan clearFields();

    LockModeType getReadLockMode();

    FetchPlan setReadLockMode(LockModeType mode);

    LockModeType getWriteLockMode();

    FetchPlan setWriteLockMode(LockModeType mode);

    int getLockTimeout();

    FetchPlan setLockTimeout(int timeout);

    int getQueryTimeout();

    FetchPlan setQueryTimeout(int timeout);

    FetchPlan setHint(String key, Object value);
}
