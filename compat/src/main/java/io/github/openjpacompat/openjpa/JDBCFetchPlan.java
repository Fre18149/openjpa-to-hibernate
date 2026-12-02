package io.github.openjpacompat.openjpa;

/** Stand-in for {@code org.apache.openjpa.persistence.jdbc.JDBCFetchPlan}: SQL tuning options (no functional effect). */
public interface JDBCFetchPlan extends FetchPlan {

    FetchMode getEagerFetchMode();

    JDBCFetchPlan setEagerFetchMode(FetchMode mode);

    FetchMode getSubclassFetchMode();

    JDBCFetchPlan setSubclassFetchMode(FetchMode mode);
}
