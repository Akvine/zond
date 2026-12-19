package ru.akvine.zond.rules.support;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.visitor.VoidVisitor;
import org.junit.jupiter.api.Test;
import ru.akvine.zond.loaders.TypeImports;

import static org.assertj.core.api.Assertions.assertThat;

public class RepositoryLookupPrecisionTest {
    @Test
    public void explicitImportsRuleOutUnrelatedTypesButNotRepositories() {
        assertThat(repositoryCall("import external.tools.Index;", "Index", "repository")).isFalse();
        assertThat(repositoryCall("import shop.api.Index;", "Index", "repository")).isFalse();
        assertThat(repositoryCall("import shop.api.UserDao;", "UserDao", "userDao")).isTrue();
        assertThat(repositoryCall("import external.tools.*;", "Index", "repository")).isTrue();
        assertThat(repositoryCall("import static external.tools.Types.Index;", "Index", "repository")).isTrue();
        assertThat(repositoryCall("", "Unknown", "cache")).isFalse();
    }

    @Test
    public void doesNotReadEveryImportAgainForEachUnresolvedCall() {
        CompilationUnit unit = StaticJavaParser.parse("""
                package shop.orders;
                class Service {
                    void run() { cache.get(); repository.find(); }
                }
                """);
        CountingImport declaration = new CountingImport();
        unit.getImports().add(declaration);
        TypeImports.install(unit);
        int reads = declaration.reads;
        for (MethodCallExpr call : unit.findAll(MethodCallExpr.class)) {
            assertThat(Repositories.isRepositoryCall(call)).isEqualTo(call.getNameAsString().equals("find"));
        }
        assertThat(declaration.reads).isEqualTo(reads);
    }

    @Test
    public void simpleReceiverSkipsPrintingAndOtherExpressionsKeepTheirSpelling() {
        Expression scope = StaticJavaParser.parseExpression("(/* comment */\n\n repository)");
        assertThat(MethodCalls.receiverName(scope)).isEqualTo(Nodes.unwrap(scope).toString());
        assertThat(MethodCalls.receiverName(new UnprintableName())).isEqualTo("orders");
        assertThat(MethodCalls.receiverName(StaticJavaParser.parseExpression("this.client"))).isEqualTo("client");
        assertThat(MethodCalls.receiverName(StaticJavaParser.parseExpression("service.getRepo()"))).isEqualTo("getRepo");
        assertThat(MethodCalls.receiverName(StaticJavaParser.parseExpression("clients[0]"))).isEqualTo("clients[0]");
    }

    private static boolean repositoryCall(String imports, String type, String receiver) {
        CompilationUnit unit = StaticJavaParser.parse("package shop.api.orders; " + imports
                + " class Service { " + type + " " + receiver + "; void run() { " + receiver + ".find(); } }");
        TypeImports.install(unit);
        return Repositories.isRepositoryCall(unit.findFirst(MethodCallExpr.class).orElseThrow());
    }

    public static final class CountingImport extends ImportDeclaration {
        private int reads;

        public CountingImport() {
            super("external.tools.Index", false, false);
        }

        @Override
        public String getNameAsString() {
            reads++;
            return super.getNameAsString();
        }
    }

    public static final class UnprintableName extends NameExpr {
        public UnprintableName() {
            super("orders");
        }

        @Override
        public <A> void accept(VoidVisitor<A> visitor, A argument) {
            throw new AssertionError("Unexpected pretty printing");
        }
    }
}
