package io.github.openjpacompat;

import java.net.URL;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import javax.persistence.EntityManagerFactory;
import javax.persistence.SharedCacheMode;
import javax.persistence.ValidationMode;
import javax.persistence.spi.ClassTransformer;
import javax.persistence.spi.PersistenceUnitInfo;
import javax.persistence.spi.PersistenceUnitTransactionType;
import javax.sql.DataSource;

import org.hibernate.jpa.HibernatePersistenceProvider;

/**
 * Hibernate's provider, plus: OpenJPA properties are translated (wherever they come from),
 * OpenJPA-compatible defaults are added, and the DB catalog is loaded for name resolution.
 */
public class CompatHibernatePersistenceProvider extends HibernatePersistenceProvider {

    @Override
    @SuppressWarnings({"rawtypes", "unchecked"})
    public EntityManagerFactory createContainerEntityManagerFactory(PersistenceUnitInfo info, Map properties) {
        PersistenceUnitInfo translatedInfo = translate(info);
        Map<String, Object> map = prepare(translatedInfo, properties);
        DataSource ds = translatedInfo.getNonJtaDataSource() != null ? translatedInfo.getNonJtaDataSource() : translatedInfo.getJtaDataSource();
        boolean catalog = CompatSettings.flag(map, CompatSettings.CATALOG_NAMING,
                CompatSettings.flag(translatedInfo.getProperties(), CompatSettings.CATALOG_NAMING, true));
        if (catalog && ds != null) {
            String schema = CompatSettings.get(map, "hibernate.default_schema",
                    CompatSettings.get(translatedInfo.getProperties(), "hibernate.default_schema", null));
            DbCatalog.bind(DbCatalog.load(ds, schema));
        }
        try {
            return super.createContainerEntityManagerFactory(translatedInfo, map);
        } finally {
            DbCatalog.unbind();
        }
    }

    @Override
    @SuppressWarnings({"rawtypes", "unchecked"})
    public void generateSchema(PersistenceUnitInfo info, Map map) {
        PersistenceUnitInfo translatedInfo = translate(info);
        super.generateSchema(translatedInfo, prepare(translatedInfo, map));
    }

    private static PersistenceUnitInfo translate(PersistenceUnitInfo info) {
        return new TranslatedPersistenceUnitInfo(info, OpenJpaPropertyTranslator.translate(info.getProperties()), managedClassesAndPackages(info));
    }

    /**
     * Like Spring's SpringHibernateJpaPersistenceProvider: hand the scanned package names (package-info.java) to
     * Hibernate as well, so package-level annotations - e.g. a global @SequenceGenerator / @GenericGenerator,
     * @NamedQuery, @TypeDef, @FilterDef - are not lost.
     */
    private static List<String> managedClassesAndPackages(PersistenceUnitInfo info) {
        List<String> merged = new java.util.ArrayList<String>(info.getManagedClassNames());
        if (info instanceof org.springframework.orm.jpa.persistenceunit.SmartPersistenceUnitInfo) {
            for (String pkg : ((org.springframework.orm.jpa.persistenceunit.SmartPersistenceUnitInfo) info).getManagedPackages()) {
                if (!merged.contains(pkg)) {
                    merged.add(pkg);
                }
            }
        }
        // OpenJPA also honoured package annotations of listed classes (persistence.xml <class> lists): add those packages
        ClassLoader cl = info.getClassLoader() != null ? info.getClassLoader() : CompatHibernatePersistenceProvider.class.getClassLoader();
        for (String cls : info.getManagedClassNames()) {
            int dot = cls.lastIndexOf('.');
            String pkg = dot > 0 ? cls.substring(0, dot) : null;
            if (pkg != null && !merged.contains(pkg)) {
                try {
                    Class.forName(pkg + ".package-info", false, cl);
                    merged.add(pkg);
                } catch (ClassNotFoundException | LinkageError noPackageInfo) {
                    // nothing declared at package level
                }
            }
        }
        return merged;
    }

    private static Map<String, Object> prepare(PersistenceUnitInfo info, Map<?, ?> properties) {
        OpenJpaPropertyTranslator.Result r = OpenJpaPropertyTranslator.translate(properties);
        OpenJpaPropertyTranslator.failOnBlockers(r, properties);
        Map<String, Object> map = new LinkedHashMap<String, Object>(r.settings);
        OpenJpaPropertyTranslator.applyDefaults(map, info.getProperties());
        return map;
    }

    /** Delegating PersistenceUnitInfo with translated properties and the Hibernate provider name. */
    static final class TranslatedPersistenceUnitInfo implements PersistenceUnitInfo {
        private final PersistenceUnitInfo d;
        private final Properties props;
        private final List<String> managed;

        TranslatedPersistenceUnitInfo(PersistenceUnitInfo d, Properties props, List<String> managed) {
            this.d = d;
            this.props = props;
            this.managed = managed;
        }

        @Override public String getPersistenceUnitName() { return d.getPersistenceUnitName(); }
        @Override public String getPersistenceProviderClassName() { return HibernatePersistenceProvider.class.getName(); }
        @Override public PersistenceUnitTransactionType getTransactionType() { return d.getTransactionType(); }
        @Override public DataSource getJtaDataSource() { return d.getJtaDataSource(); }
        @Override public DataSource getNonJtaDataSource() { return d.getNonJtaDataSource(); }
        @Override public List<String> getMappingFileNames() { return d.getMappingFileNames(); }
        @Override public List<URL> getJarFileUrls() { return d.getJarFileUrls(); }
        @Override public URL getPersistenceUnitRootUrl() { return d.getPersistenceUnitRootUrl(); }
        @Override public List<String> getManagedClassNames() { return managed; }
        @Override public boolean excludeUnlistedClasses() { return d.excludeUnlistedClasses(); }
        @Override public SharedCacheMode getSharedCacheMode() { return d.getSharedCacheMode(); }
        @Override public ValidationMode getValidationMode() { return d.getValidationMode(); }
        @Override public Properties getProperties() { return props; }
        @Override public String getPersistenceXMLSchemaVersion() { return d.getPersistenceXMLSchemaVersion(); }
        @Override public ClassLoader getClassLoader() { return d.getClassLoader(); }
        @Override public void addTransformer(ClassTransformer transformer) { d.addTransformer(transformer); }
        @Override public ClassLoader getNewTempClassLoader() { return d.getNewTempClassLoader(); }
    }
}
