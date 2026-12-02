import sys, pathlib, textwrap, shutil
root = pathlib.Path(sys.argv[1]); shutil.rmtree(root, ignore_errors=True)
def w(rel, s):
    p = root / rel; p.parent.mkdir(parents=True, exist_ok=True); p.write_text(textwrap.dedent(s).lstrip("\n"), encoding="utf-8")
w("pom.xml", """
<project>
  <modelVersion>4.0.0</modelVersion>
  <parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>2.7.18</version>
  </parent>
  <groupId>com.acme</groupId>
  <artifactId>shop-parent</artifactId>
  <packaging>pom</packaging>
  <properties>
    <openjpa.version>3.2.2</openjpa.version>
  </properties>
  <modules><module>core</module><module>app</module></modules>
</project>
""")
w("core/pom.xml", """
<project>
  <parent><groupId>com.acme</groupId><artifactId>shop-parent</artifactId><version>1.0</version></parent>
  <artifactId>shop-core</artifactId>
  <dependencies>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-data-jpa</artifactId>
      <exclusions>
        <exclusion><groupId>org.hibernate</groupId><artifactId>hibernate-core</artifactId></exclusion>
      </exclusions>
    </dependency>
    <dependency>
      <groupId>org.apache.openjpa</groupId>
      <artifactId>openjpa</artifactId>
      <version>${openjpa.version}</version>
    </dependency>
  </dependencies>
  <build>
    <plugins>
      <plugin>
        <groupId>org.apache.openjpa</groupId>
        <artifactId>openjpa-maven-plugin</artifactId>
        <version>${openjpa.version}</version>
      </plugin>
      <plugin>
        <groupId>org.apache.maven.plugins</groupId>
        <artifactId>maven-surefire-plugin</artifactId>
        <configuration>
          <argLine>-Xmx1g -javaagent:${settings.localRepository}/org/apache/openjpa/openjpa/${openjpa.version}/openjpa-${openjpa.version}.jar</argLine>
        </configuration>
      </plugin>
    </plugins>
  </build>
</project>
""")
w("app/pom.xml", """
<project>
  <parent><groupId>com.acme</groupId><artifactId>shop-parent</artifactId><version>1.0</version></parent>
  <artifactId>shop-app</artifactId>
  <dependencies>
    <dependency><groupId>com.acme</groupId><artifactId>shop-core</artifactId></dependency>
    <dependency><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-web</artifactId></dependency>
  </dependencies>
</project>
""")
w("core/src/main/java/com/acme/shop/model/Customer.java", """
package com.acme.shop.model;

import java.util.List;
import java.util.Set;
import javax.persistence.*;
import org.apache.openjpa.persistence.ElementDependent;
import org.apache.openjpa.persistence.ExternalValues;
import org.apache.openjpa.persistence.FetchAttribute;
import org.apache.openjpa.persistence.FetchGroup;
import org.apache.openjpa.persistence.FetchGroups;
import org.apache.openjpa.persistence.ReadOnly;
import org.apache.openjpa.persistence.Type;
import org.apache.openjpa.persistence.jdbc.ElementJoinColumn;
import org.apache.openjpa.persistence.jdbc.ForeignKey;
import org.apache.openjpa.persistence.jdbc.Index;

/** A customer. @Entity mentioned in a comment must not confuse anything; "select ?" in a comment too. */
@Entity
@Table(name = "CUSTOMER")
@FetchGroups({
    @FetchGroup(name = "withOrders", attributes = {@FetchAttribute(name = "orders"), @FetchAttribute(name = "tags", recursionDepth = 2)})
})
@NamedQuery(name = "Customer.byName", query = "select c from Customer c where c.name = ? and c.status = ?")
public class Customer {
    @Id
    @GeneratedValue
    private Long id;

    @Index(name = "IDX_CUST_NAME")
    private String name;

    @ExternalValues({"ACTIVE=A", "INACTIVE=I"})
    private String status;

    @ExternalValues({"true=1", "false=0"})
    @Type(int.class)
    private boolean vip;

    private char category;

    @Embedded
    private Address address;

    @OneToMany(fetch = FetchType.EAGER, cascade = CascadeType.ALL)
    @ElementDependent
    @ElementJoinColumn(name = "CUSTOMER_ID", target = "ID")
    private List<PurchaseOrder> orders;

    @ManyToMany(fetch = FetchType.EAGER)
    private List<Tag> tags;

    @ManyToOne(fetch = FetchType.LAZY)
    @ForeignKey
    private Region region;

    @ReadOnly
    @Column(name = "CREATED_BY")
    private String createdBy;

    public Customer(String name) { this.name = name; }

    public Long getId() { return id; }

    @Override
    public boolean equals(Object o) {
        if (o == null || getClass() != o.getClass()) return false;
        return id != null && id.equals(((Customer) o).id);
    }

    @Override
    public int hashCode() { return 31; }
}
""")
w("core/src/main/java/com/acme/shop/model/Address.java", """
package com.acme.shop.model;
import javax.persistence.Embeddable;
@Embeddable
public class Address {
    private String street;
    private String city;
}
""")
w("core/src/main/java/com/acme/shop/model/PurchaseOrder.java", """
package com.acme.shop.model;

import javax.persistence.*;

@Entity
public class PurchaseOrder {
    @Id @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "orderSeq")
    @SequenceGenerator(name = "orderSeq", sequenceName = "ORDER_SEQ", allocationSize = 20)
    private long id;

    @Version
    private int version;
}
""")
w("core/src/main/java/com/acme/shop/model/Tag.java", """
package com.acme.shop.model;

import javax.persistence.*;

@Entity
@TableGenerator(name = "tagGen", table = "ID_GEN", pkColumnName = "GEN_NAME", valueColumnName = "GEN_VAL", pkColumnValue = "TAG", allocationSize = 10)
public class Tag {
    @Id
    @GeneratedValue(strategy = GenerationType.TABLE, generator = "tagGen")
    private Integer id;
}
""")
w("core/src/main/java/com/acme/shop/model/Region.java", """
package com.acme.shop.model;

import javax.persistence.*;
import org.apache.openjpa.persistence.jdbc.VersionColumn;
import org.apache.openjpa.persistence.DataCache;

@Entity
@VersionColumn(name = "VERSN")
@DataCache(enabled = false)
public class Region {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Integer id;
    @Column(name = "CODE")
    private String code;
}
""")
w("core/src/main/java/com/acme/shop/model/Document.java", """
package com.acme.shop.model;

import javax.persistence.*;

@Entity
public class Document {
    @Id
    @GeneratedValue(generator = "uuid-hex")
    private String id;
}
""")
w("core/src/main/java/com/acme/shop/model/AuditEntry.java", """
package com.acme.shop.model;

import javax.persistence.*;
import org.apache.openjpa.persistence.DataStoreId;

@Entity
@DataStoreId
public class AuditEntry {
    private String text;
}
""")
w("core/src/main/java/com/acme/shop/service/CustomerService.java", """
package com.acme.shop.service;

import java.util.List;
import javax.persistence.EntityManager;
import javax.persistence.PersistenceContext;
import org.apache.openjpa.persistence.OpenJPAEntityManager;
import org.apache.openjpa.persistence.OpenJPAPersistence;
import org.apache.openjpa.persistence.OpenJPAQuery;
import org.apache.openjpa.persistence.OptimisticException;
import org.apache.openjpa.persistence.EntityExistsException;
import com.acme.shop.model.Customer;

public class CustomerService {
    @PersistenceContext
    private EntityManager em;

    public Long create(String name) {
        Customer c = new Customer(name);
        em.persist(c);
        Object oid = OpenJPAPersistence.cast(em).getObjectId(c);
        return c.getId();
    }

    public List<Customer> find(String name, String status) {
        OpenJPAEntityManager oem = OpenJPAPersistence.cast(em);
        oem.getFetchPlan().addFetchGroup("withOrders");
        OpenJPAQuery<Customer> q = oem.createQuery("select c from Customer c where c.name = ? and c.status = ? and c.x = '?'", Customer.class);
        q.setParameter(1, name).setParameter(2, status);
        return q.getResultList();
    }

    public void save(Customer c) {
        try {
            em.merge(c);
        } catch (OptimisticException e) {
            throw e;
        } catch (EntityExistsException e) {
            throw new IllegalStateException(e);
        }
    }
}
""")
w("core/src/main/java/com/acme/shop/config/OpenJpaVendorAdapter.java", """
package com.acme.shop.config;

import org.apache.openjpa.persistence.PersistenceProviderImpl;
import org.springframework.orm.jpa.vendor.AbstractJpaVendorAdapter;

public class OpenJpaVendorAdapter extends AbstractJpaVendorAdapter {
    private final PersistenceProviderImpl provider = new PersistenceProviderImpl();
    public javax.persistence.spi.PersistenceProvider getPersistenceProvider() { return provider; }
}
""")
w("core/src/main/java/com/acme/shop/config/JpaConfig.java", """
package com.acme.shop.config;

import java.util.HashMap;
import java.util.Map;
import org.springframework.orm.jpa.vendor.AbstractJpaVendorAdapter;

public class JpaConfig {
    protected AbstractJpaVendorAdapter createJpaVendorAdapter() {
        return new OpenJpaVendorAdapter();
    }

    protected Map<String, Object> getVendorProperties() {
        Map<String, Object> m = new HashMap<>();
        m.put("openjpa.Log", "SQL=TRACE");
        m.put("openjpa.jdbc.Schema", "SHOP");
        return m;
    }
}
""")
w("core/src/main/resources/META-INF/persistence.xml", """
<?xml version="1.0"?>
<persistence>
  <persistence-unit name="shop">
    <provider>org.apache.openjpa.persistence.PersistenceProviderImpl</provider>
    <properties>
      <property name="openjpa.Sequence" value="table(Table=OPENJPA_SEQUENCE_TABLE, Increment=50)"/>
      <property name="openjpa.InverseManager" value="true"/>
    </properties>
  </persistence-unit>
</persistence>
""")
w("app/src/main/java/com/acme/shop/ShopApplication.java", """
package com.acme.shop;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ShopApplication {
    public static void main(String[] args) { SpringApplication.run(ShopApplication.class, args); }
}
""")
w("app/src/main/resources/application.properties", """
spring.jpa.database-platform=org.apache.openjpa.jdbc.sql.DB2Dictionary
spring.jpa.properties.openjpa.jdbc.TransactionIsolation=read-committed
""")
w("Dockerfile", """
FROM eclipse-temurin:11
ENV JAVA_OPTS="-Xmx512m -javaagent:/app/lib/openjpa-3.2.2.jar"
""")
print("ok")
