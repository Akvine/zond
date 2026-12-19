package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.logical.MyBatisUnrestrictedChangeRule;
import ru.akvine.zond.rules.logical.NullableColumnInQueryRule;
import ru.akvine.zond.rules.logical.SqlNullComparisonRule;
import ru.akvine.zond.rules.logical.UnknownSqlColumnRule;
import ru.akvine.zond.rules.support.SqlSources;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

public class MyBatisQueryPrecisionTest {
    @TempDir
    public Path directory;

    public ScanContext mapper(String body) {
        return new ProjectFixture(directory).write("db/migration/V1__schema.sql",
                "create table users (id bigint primary key, login varchar(32));")
                .write("Users.xml", "<mapper namespace=\"Users\">\n" + body + "\n</mapper>").context();
    }

    @Test
    public void expandsIncludesEvenWhenDefinedLaterAndChecksConditionalPaths() {
        ScanContext context = mapper("""
                <select id="search">
                  select <include refid="Users.fields"/> from users u
                  <where><if test="name != null">and u.missing=#{name,jdbcType=VARCHAR}</if></where>
                </select>
                <sql id="fields">u.id, <include refid="login"/></sql>
                <sql id="login">u.login</sql>
                <select id="ok">select id from users <where>and id=#{identifier}</where></select>
                """);
        assertThat(new UnknownSqlColumnRule().checkContext(context)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("users.missing").doesNotContain("identifier", "jdbcType");
            assertThat(issue.line()).isEqualTo(2);
        });
    }

    @Test
    public void detectsEmptyWhereAndUnrestrictedChangesOnce() {
        ScanContext context = mapper("""
                <delete id="clear">delete from users <where><if test="id != null">and id=#{id}</if></where></delete>
                <update id="edit">
                  update users <set>login=#{login},</set>
                  <trim prefix="WHERE" prefixOverrides="AND |OR "><if test="onlyOne">AND id=#{id}</if></trim>
                </update>
                <delete id="all">delete from users where 1=1</delete>
                <delete id="ok">delete from users <where>id=#{id}<if test="ok">and login=#{login}</if></where></delete>
                """);
        assertThat(new MyBatisUnrestrictedChangeRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(2, 3, 7);
        assertThat(new UnknownSqlColumnRule().checkContext(context)).isEmpty();
    }

    @Test
    public void chooseAndOppositeTestsCannotLoseBothFilters() {
        ScanContext context = mapper("""
                <delete id="one">delete from users
                  <where>
                    <choose>
                      <when test="id != null">id=#{id}</when>
                      <otherwise>login=#{login}</otherwise>
                    </choose>
                  </where>
                </delete>
                <delete id="two">delete from users
                  <where>
                    <if test="id == null">login=#{login}</if>
                    <if test="id!=null">id=#{id}</if>
                  </where>
                </delete>
                <delete id="three">delete from users <if test="true">where id=#{id}</if></delete>
                """);
        assertThat(SqlSources.of(context)).hasSize(5);
        assertThat(new MyBatisUnrestrictedChangeRule().checkContext(context)).isEmpty();
    }

    @Test
    public void refusesUnknownSubstitutionsUnboundedLoopsAndCyclicFragments() {
        ScanContext context = mapper("""
                <sql id="a"><include refid="b"/></sql>
                <sql id="b"><include refid="a"/></sql>
                <delete id="cycle">delete from users <include refid="a"/></delete>
                <delete id="unknown">delete from users <include refid="Filters.common"/></delete>
                <delete id="text">delete from users ${filter}</delete>
                <delete id="loop">delete from users <foreach collection="ids" item="id">#{id}</foreach></delete>
                """);
        assertThat(SqlSources.of(context)).isEmpty();
        assertThat(new MyBatisUnrestrictedChangeRule().checkContext(context)).isEmpty();
    }

    @Test
    public void parsesCdataEscapedOperatorsAndIgnoresCommentedCommandsWithLegacyDoctype() {
        ScanContext context = new ProjectFixture(directory).write("Users.xml", """
                <!DOCTYPE mapper SYSTEM "file:///missing/mybatis-3-mapper.dtd">
                <mapper namespace="Users">
                  <!-- <delete id="gone">delete from users</delete> -->
                  <select id="bad"><![CDATA[select id from users where id <> null]]></select>
                  <select id="alsoBad">select id from users where login &lt;&gt; null</select>
                </mapper>
                """).context();
        assertThat(new MyBatisUnrestrictedChangeRule().checkContext(context)).isEmpty();
        assertThat(new SqlNullComparisonRule().checkContext(context)).extracting(Violation::line)
                .containsExactlyInAnyOrder(4, 5);
    }

    @Test
    public void malformedDocumentNeverBecomesAnUnrestrictedStatement() {
        ScanContext context = mapper("<delete id=\"one\">delete from users <if test=\"id\">where id=#{id}</delete>");
        assertThat(SqlSources.of(context)).isEmpty();
    }

    @Test
    public void doesNotConfuseSybaseAssignmentInIncludedScriptWithAPredicate() {
        ScanContext context = mapper("""
                <sql id="assign">
                  select id from users where id = 1
                  /* where missing = NULL */
                  select @last = @current
                  select @current = NULL
                </sql>
                <select id="a"><include refid="assign"/> select id from users</select>
                <select id="b"><include refid="assign"/> select id from users where login = NULL</select>
                """);
        assertThat(new NullableColumnInQueryRule().checkContext(context)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("login = NULL").doesNotContain("current");
            assertThat(issue.line()).isEqualTo(9);
        });
    }
}
