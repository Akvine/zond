package ru.akvine.zond.rules.examples;

import static ru.akvine.zond.rules.examples.RuleExample.change;

import java.util.List;
import java.util.Map;

public final class HibernateContracts {
    private HibernateContracts() {
    }

    public static List<RuleExample> cases() {
        return List.of(
                change(800, """
                        import jakarta.persistence.*;
                        import org.hibernate.annotations.SQLDelete;
                        @Entity
                        @SQLDelete(sql = "UPDATE contracts SET archived = true WHERE id = ?")
                        class Contract {
                            @Id public Long id;
                            @Version public long revision;
                        }
                        """,
                        "WHERE id = ?", "WHERE id = ? AND revision = ?"),
                change(801, """
                        import jakarta.persistence.*;
                        import org.hibernate.annotations.SQLDelete;
                        @Entity
                        @SQLDelete(sql = "DELETE FROM invoices WHERE rev = ? AND key_no = ?")
                        class Invoice {
                            @Version public int rev;
                            @Id @Column(name = "key_no") public Long invoiceId;
                        }
                        """,
                        "rev = ? AND key_no = ?", "key_no = ? AND rev = ?"),
                change(802, """
                        import jakarta.persistence.*;
                        import org.hibernate.annotations.SQLDelete;
                        import org.hibernate.annotations.SQLRestriction;
                        @Entity
                        @SQLDelete(sql = "UPDATE accounts SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?")
                        @SQLRestriction("deleted_at IS NOT NULL")
                        class Account {
                            @Id public Long id;
                            @Column(name = "deleted_at") public java.time.Instant deleted;
                        }
                        """,
                        "IS NOT NULL", "IS NULL"),
                change(803, """
                        import jakarta.persistence.*;
                        import org.hibernate.annotations.SQLRestriction;
                        @Entity
                        @SQLRestriction("visible = :visible")
                        class Notice {
                            @Id public int id;
                            public boolean visible;
                        }
                        """,
                        ":visible", "true"),
                change(804, """
                        import jakarta.persistence.*;
                        import org.hibernate.annotations.SoftDelete;
                        @Entity @SoftDelete(columnName = "removed")
                        class Article {
                            @Id public long id;
                            @Column(name = "removed", updatable = false) public boolean removed;
                        }
                        """,
                        "updatable = false", "insertable = false, updatable = false"),
                change(805, """
                        import jakarta.persistence.*;
                        import org.hibernate.Session;
                        import org.hibernate.annotations.*;
                        @Entity
                        @FilterDef(name="active", applyToLoadByKey=false)
                        @Filter(name="active", condition="archived = false")
                        class Customer {
                            @Id public long id;
                            public boolean archived;

                            public static Customer load(Session session, long id) {
                                session.enableFilter("active");
                                return session.find(Customer.class, id);
                            }
                        }
                        """,
                        "applyToLoadByKey=false", "applyToLoadByKey=true"),
                change(806, """
                        import jakarta.persistence.*;
                        import org.hibernate.Session;
                        import org.hibernate.annotations.*;
                        @Entity
                        @FilterDef(name="zone", parameters=@ParamDef(name="region", type=String.class))
                        @Filter(name="zone", condition="region = :region")
                        class City {
                            @Id public long id;
                            public String region;

                            public static void configure(Session session) {
                                session.enableFilter("zone").setParameter("area", "east");
                            }
                        }
                        """,
                        "\"area\"", "\"region\""),
                change(807, """
                        import jakarta.persistence.*;
                        import org.hibernate.Session;
                        import org.hibernate.annotations.*;
                        @Entity
                        @SQLDelete(sql = "update memo set archived = true where id = ?")
                        @SQLRestriction("archived = false")
                        class Memo {
                            @Id public long id;
                            public boolean archived;

                            public static void purge(Session session) {
                                session.createMutationQuery("delete from Memo where id = 5").executeUpdate();
                            }
                        }
                        """,
                        "delete from Memo", "update Memo set archived = true"),
                change(808, """
                        import jakarta.persistence.*;
                        import org.hibernate.Session;
                        import org.hibernate.annotations.*;
                        @Entity
                        @Immutable
                        class Category {
                            @Id public long id;
                            public String title;

                            public static void rename(Session session) {
                                Category category = session.find(Category.class, 1L);
                                category.title = "Cloud";
                                session.flush();
                            }
                        }
                        """,
                        "@Immutable", ""),
                change(809, """
                        import jakarta.persistence.*;
                        import org.springframework.transaction.annotation.Transactional;
                        @Entity class OrderLine {
                            @Id public long id;
                        }
                        class Orders {
                            @PersistenceContext private EntityManager manager;
                            public void reserve(long id) {
                                manager.find(OrderLine.class, id, LockModeType.PESSIMISTIC_WRITE);
                            }
                        }
                        """,
                        "public void reserve", "@Transactional public void reserve"),
                change(810, """
                        import jakarta.persistence.*;
                        import org.springframework.transaction.annotation.Transactional;
                        class Cleanup {
                            @PersistenceContext private EntityManager manager;
                            public int removeExpired() {
                                Query delete = manager.createQuery("delete from Item e where e.active = false");
                                return delete.executeUpdate();
                            }
                        }
                        """,
                        "public int removeExpired", "@Transactional public int removeExpired"),
                change(811, """
                        import jakarta.persistence.*;
                        import org.hibernate.Session;
                        import org.hibernate.annotations.Cache;
                        import org.hibernate.annotations.CacheConcurrencyStrategy;

                        @Entity
                        @Cache(usage = CacheConcurrencyStrategy.READ_ONLY)
                        class Price {
                            @Id public long id;
                            public long cents;
                            public static void adjust(Session session) {
                                Price row = session.find(Price.class, 1L);
                                row.cents = 50;
                                session.flush();
                            }
                        }
                        """,
                        "READ_ONLY", "READ_WRITE"),
                new RuleExample(812,
                        Map.of("src/main/java/Titles.java", """
                        import org.hibernate.Session;
                        class Titles {
                            public void list(Session session) {
                                session.createQuery("select title from Book", String.class).setCacheable(true).getResultList();
                            }
                        }
                        """, "src/main/resources/application.properties", "spring.jpa.properties.hibernate.cache.use_query_cache=false"),
                        Map.of("src/main/java/Titles.java", """
                        import org.hibernate.Session;
                        class Titles {
                            public void list(Session session) {
                                session.createQuery("select title from Book", String.class).setCacheable(true).getResultList();
                            }
                        }
                        """, "src/main/resources/application.properties", "spring.jpa.properties.hibernate.cache.use_query_cache=true")),
                change(813, """
                        import jakarta.persistence.*;
                        import org.hibernate.Session;
                        @Entity
                        class Category {
                            @Id public long id;
                            public String title;

                            public static void rename(Session session) {
                                Category category = session.find(Category.class, 1L);
                                session.setReadOnly(category, true);
                                category.title = "Cloud";
                                session.flush();
                            }
                        }
                        """,
                        "category, true", "category, false"),
                change(814, """
                        import jakarta.persistence.*;
                        import org.hibernate.Session;
                        @Entity
                        class Category {
                            @Id public long id;
                            public String title;

                            public static void rename(Session session) {
                                Category category = session.find(Category.class, 1L);
                                session.detach(category);
                                category.title = "Cloud";
                                session.flush();
                            }
                        }
                        """,
                        "        session.detach(category);", ""));
    }
}
