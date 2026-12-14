package ru.akvine.zond.rules;

import static org.assertj.core.api.Assertions.assertThat;

import static ru.akvine.zond.rules.flow.FlowAnalysis.Kind.*;

import org.junit.jupiter.api.Test;

import ru.akvine.zond.models.ConfigFile;
import ru.akvine.zond.models.ScanContext;
import ru.akvine.zond.models.SourceFile;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.flow.FlowAnalysis;
import ru.akvine.zond.rules.flow.FlowAnalysis.Kind;
import ru.akvine.zond.rules.flow.FlowAnalysis.Located;
import ru.akvine.zond.rules.flow.SmtOptions;
import ru.akvine.zond.rules.logical.NullableDereferenceRule;
import ru.akvine.zond.rules.logical.ProfileSpecificBeanMissingRule;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarOutputStream;

class DeepAnalysisTest {
    private List<Integer> lines(String code) { return lines(DIVISION_BY_ZERO, code, true); }

    private List<Integer> lines(FlowAnalysis.Kind kind, String code, boolean solver) {
        List<SourceFile> sources = RuleTests.project(Map.of("Sample.java", "import java.util.*; class Sample {\n" + code + "}"));
        return FlowAnalysis.of(sources, new SmtOptions(solver, 2000, 40, true, true, true))
                .findings(Set.of(kind)).stream().map(f -> f.finding().node().getBegin().orElseThrow().line - 1)
                .sorted().toList();
    }

    @Test
    public void mapAndListSnapshots() {
        assertThat(lines("""
                int bad() { Map<String,Integer> m=new HashMap<>(); m.put("k",0); return 1/m.get("k"); }
                int safe() { Map<String,Integer> m=new HashMap<>(); m.put("k",0); m.put("k",2); return 1/m.get("k"); }
                int alias() { Map<String,Integer> m=new HashMap<>(); var a=m; a.put("k",0); return 1/m.get("k"); }
                int defaults() { var m=Map.of("b",2); return 1/m.getOrDefault("a",0); }
                int read(Map<String,Integer> m) { return m.get("k"); }
                int other() { var m=Map.of("k",0); return 1/read(m); }
                int list() { var n = new ArrayList<Integer>(); n.add(4); n.set(0,0); return 1/n.get(0); }
                int keys() { var a=Map.of(1,0,"1",42); return 1/a.get("1"); }
                """)).containsExactly(1,3,4,6,7);
    }

    @Test
    public void callbacksAndEscapes() {
        assertThat(lines("""
                static class Box { int n; }
                int call() { IntUnaryOperator minus = x -> x-4; return 10/minus.applyAsInt(4); }
                int positive() { IntUnaryOperator minus = x -> x-4; return 10/minus.applyAsInt(5); }
                int indirect() { IntSupplier value = () -> 0; return 10/value.getAsInt(); }
                int escape(Box b) { b.n=0; unknown(b); return 10/b.n; }
                int async(Box b) { b.n=0; executor.submit(() -> b.n=1); return 10/b.n; }
                """)).containsExactly(2,4);
    }

    @Test
    public void validatedStringSizeAndPatterns() {
        assertThat(lines("""
                @Service @Validated static class Checked {
                    public int bad(@NotNull @Size(max=0) String text) { return 1/text.length(); }
                    public int ok(@NotNull @Size(min=1) String text) { return 1/text.length(); }
                }
                int text() { return 1/("Ax".replace("x","B").concat("c").length()-3); }
                """)).containsExactly(2,5);
    }

    @Test
    public void guardedReturns() {
        assertThat(lines("""
                static int adjust(int x) { if (x < 0) return x-1; if (x == 0) return 7; return x+1; }
                int bad(int n) { if(n<0) return 10/(adjust(n)-n+1); return 1; }
                int ok(int n) { if(n<0) return 10/(adjust(n)-n-1); return 1; }
                """)).containsExactly(2);
    }

    @Test
    public void disjunctionsAndAliases() {
        assertThat(lines(DIVISION_BY_ZERO, """
                static class Box { int n; }
                int a(Box x, Box y) { if (x==y) { x.n=0; return 10/y.n; } return 0; }
                int b(Box x, Box y) { if (x!=y) { x.n=0; y.n=1; return 10/y.n; } return 0; }
                int c(int i) {
                    int x,y;
                    if (i<0) { x=2; y=9; } else if (i>0) { x=3; y=5; } else { x=7; y=0; }
                    if(x>4) return 10/y;
                    return 0;
                }
                """, false)).containsExactly(2, 7);
    }

    @Test
    public void projectionAndBackwardSliceWithoutSolver() {
        assertThat(lines(DIVISION_BY_ZERO,"""
                int slice(int x,boolean b) { if(x<0||x>20)return 0; int a=x+1; int y; if(b)y=a*2;else y=a*2; if(y==6)return 1/(x-2);return 1; }
                int changed(int x) { if(x<0||x>20)return 0; int a=x+1; int y=a*2; x=4; if(y==6)return 1/(x-2);return 1; }
                int square(int x) { if(x>=0 && x<20 && x*x==9)return 1/(x-3); return 0; }
                int wrap(int x) { if(x*x==0)return 1/x;return 0; }
                int product(int x,int y) { if(x>=-8&&x<8&&y>0&&y<20&&x*y==0)return 1/x;return 0; }
                int ambiguous(int x,int y){ if(x*y==0)return 1/x;return 0; }
                """,false)).containsExactly(1,3,5);
    }

    @Test
    public void stridedIndexStaysWithinEvenSizedBuffer() {
        String program="""
                void ok(){ char[] a=new char[32];for(int i=0;i<a.length;i=i+2)a[i+1]='c'; }
                void odd(){ char[] a=new char[31];for(int i=0;i<a.length;i=i+2)a[i+1]='c'; }
                void reversed(){ char[] a=new char[32];for(int i=0;i<a.length;i=2+i)a[i+1]='c'; }
                void unsafe(){ char[] a=new char[32];for(int i=0;i<a.length;i=i+2)a[i+2]='c'; }
                """;
        assertThat(lines(INDEX_OUT_OF_BOUNDS,program,false)).containsExactly(2,4);
        assertThat(lines(INDEX_OUT_OF_BOUNDS,program,true)).containsExactly(2,4);
    }

    @Test
    public void loopAcceleration() {
        assertThat(lines(DIVISION_BY_ZERO,"""
                int sum(){ int x=0; for(int i=1;i<=100;i++)x+=i; return 1/(x-5050); }
                int down(){ int x=3; for(int i=8;i>0;i-=2){x-=i;} return 1/(x+17); }
                int early(boolean b){ int x=0; for(int i=1;i<=100;i++){ if(b)break; x+=i; } return 1/(x-5050); }
                int untouched(){ int x=1; for(int i=20;i<11;i++)x+=3; return 1/x; }
                int overflow(){ int x=2147483647; for(int i=1;i<=10;i++)x+=1; return 1/(x+2147483639); }
                """,false)).containsExactly(1,2,5);
    }

    @Test
    public void symbolicMapsAndIndexes() {
        assertThat(lines("""
                int keys(int x,int y){ Map<Integer,Integer> m=new HashMap<>();m.put(x,0);if(x==y)return 1/m.getOrDefault(y,3);return 0; }
                int overwrite(int x,int y){ Map<Integer,Integer> m=new HashMap<>();m.put(x,0);m.put(y,2);if(x==y)return 1/m.get(x);return 0; }
                int list(int n){ List<Integer> a=new ArrayList<>();a.add(n);a.add(n+1);if(n==0)return 1/a.get(n);return 0; }
                int names(String x,String y){ Map<String,Integer> m=new HashMap<>();m.put(x,0);if(x.equals(y))return 1/m.get(y);return 0; }
                int missing(int x,int y){ Map<Integer,Integer> m=new HashMap<>();m.put(x,0);if(x!=y)return 1/m.getOrDefault(y,3);return 0; }
                """)).containsExactly(1,3,4);
    }

    @Test
    public void symbolicText() {
        assertThat(lines("""
                int digits(String s){ if(s.matches("[0-9]{3}"))return 1/(s.length()-3);return 0; }
                int shorter(String s){ if(s.matches("[0-9]{2,3}"))return 1/(s.length()-3);return 0; }
                int prefix(String s){ if(s.startsWith("OK"))return 1/s.indexOf("OK");return 0; }
                int concat(String s){ String t=s.concat("!");return 1/(t.length()-s.length()-1); }
                int slice(String s){ if(s.length()>3)return 1/(s.substring(0,3).length()-3);return 0; }
                """)).containsExactly(1,3,4,5);
    }

    @Test
    public void factoryAllocationsAndFieldPaths() {
        assertThat(lines("""
                interface Op { int n(); }
                static class Zero implements Op { public int n(){return 0;} }
                static class One implements Op { public int n(){return 1;} }
                static Op forward(Op op){ return op; }
                static Op create(){ return forward(new Zero()); }
                int bad(){ Op op=create();return 1/op.n(); }
                int good(){ Op op=forward(new One());return 1/op.n(); }
                int uncertain(boolean b){ Op op=b ? new Zero() : new One();return 1/op.n(); }
                static class Box { int n; }
                static class Holder { Box box; Box getBox(){return box;} }
                int access(Holder h){ h.box=new Box();h.box.n=0;Box v=h.getBox();return 1/v.n; }
                """)).containsExactly(6,11);
    }

    @Test
    public void receiverFieldDependsOnFactorySite() {
        assertThat(lines("""
                interface Op { int n(); }
                static class Zero implements Op { public int n(){return 0;} }
                static class One implements Op { public int n(){return 1;} }
                static class Box { final Op op; Box(Op o){this.op=o;} Op read(){return op;} }
                static Box wrap(Op op){ return new Box(op); }
                int bad(){ Box b=wrap(new Zero()); Op op=b.read(); return 1/op.n(); }
                int good(){ Box b=wrap(new One()); Op op=b.read(); return 1/op.n(); }
                int direct(){ Box b=wrap(new Zero()); Op op=b.op; return 1/op.n(); }
                int uncertain(boolean v){ Box b=v ? wrap(new Zero()) : wrap(new One()); Op op=b.op; return 1/op.n(); }
                """)).containsExactly(6,8);
    }

    @Test
    public void delegationBudgetAccountsForTheWholeChain() {
        StringBuilder methods = new StringBuilder();
        for (int i = 0; i < 14; i++) {
            methods.append("int step")
                    .append(i)
                    .append("(int x) { return step")
                    .append(i + 1)
                    .append("(x); }\n");
        }
        methods.append("""
                int step14(int x) { if(x<0) return 1; return 100/x; }
                int bad() { return step0(0); }
                int safe() { return step0(1); }
                """);
        assertThat(lines(methods.toString())).containsExactly(16);
    }

    @Test
    public void deepDelegationIncludesArgumentValues() {
        StringBuilder methods = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            methods.append("int step")
                    .append(i)
                    .append("(int x) { return step")
                    .append(i + 1)
                    .append("(x); }\n");
        }
        methods.append("""
                int step10(int x) { return 100/x; }
                int bad() { return step0(0); }
                int safe() { return step0(1); }
                """);
        assertThat(lines(methods.toString())).containsExactly(12);
    }

    @Test
    public void nestedExceptionsAndRecursionWithBlocks() {
        assertThat(lines("""
                static class Parent extends RuntimeException {}
                static class Child extends Parent {}
                int caught() { int n=1; try { n=0; throw new Child(); }
                    catch(ArithmeticException other) { return 1/n; }
                    catch(Parent | IllegalArgumentException p) { return 1/n; } }
                static int step(int n) { if(n<=0) { return 0; } else { return step(n-3); } }
                int bad(int n) { return 1/step(n); }
                static int same(int n) { if(n<=0) { return 1; } else { return same(n-3); } }
                int safe(int n) { return 1/same(n); }
                """)).containsExactly(5,7);
    }

    @Test
    public void mutualRecursiveSummaries() {
        assertThat(lines("""
                static int a(int n) { return n<1 ? 0 : b(n-1); }
                static int b(int n) { return n<1 ? 0 : a(n-1); }
                int bad(int n) { return 100/a(n); }
                static int c(int n) { return n<1 ? 1 : d(n-1); }
                static int d(int n) { return n<1 ? 0 : c(n-1); }
                int maybe(int n) { return 100/c(n); }
                """)).containsExactly(3);
    }

    @Test
    public void linearDomainsWithoutSolverRespectOverflow() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int oct(int x,int y,int z) {
                    if(x<0||x>100||y<0||y>100||z<0||z>100)return 0;
                    if(x+y<=8 && y+z>=8 && x>=z) return 1/(x-z);
                    return 0;
                }
                int poly(int x,int y,int z) {
                    if(x<0||x>100||y<0||y>100||z<0||z>100)return 0;
                    if(2*x+y==z && z==10) return 1/(2*x+y-10);
                    return 0;
                }
                int wrap(int x,int y) { if (x+y==10 && x-y==2) return 1/(x-6); return 0; }
                """, false)).containsExactly(3, 8);
    }

    @Test
    public void congruencesAndPairedInduction() {
        assertThat(lines(DIVISION_BY_ZERO, """
                int first(int n) { int x = n*8; return 100/(x%4); }
                int safe(int n) { int x = n*8+1; return 100/(x%4); }
                int stride() { int r=0; for(int i=0;i<60;i+=3) r+=10/(i%3); return r; }
                """, false)).containsExactly(1,3);
        assertThat(lines("""
                int array(int[] a) { int i=0; while(i<a.length) i++; return 1/(a.length-i); }
                int pair(int n) { if(n<0)return 0; int r=0; for(int i=0,j=2;i<n;i++,j++) r+=10/(j-i-2); return r; }
                """)).containsExactly(1,2);
    }

    @Test
    public void arrayStoresAndStringPredicatesUseNativeTheories() {
        String examples = """
                int array(int[] a,int i,int j,int x) { int[] b=a; b[i]=x; if(i==j) return 10/(a[j]-x); return 0; }
                int maybe(int[] a,int i,int j,int x) { a[i]=x; return 10/(a[j]-x); }
                int safe(int[] a,int i,int x) { a[i]=x; a[i]=x+1; return 10/(a[i]-x); }
                int text(String s) { if(s.equals("hello")) return 1/(s.length()-5); return 0; }
                int prefix(String s) { if(s.startsWith("abc")) return 1/(s.length()-3); return 0; }
                int both(String s,String t) { if(s.startsWith(t) && t.startsWith(s)) return 1/(s.length()-t.length()); return 0; }
                """;
        assertThat(lines(examples)).containsExactly(1,4,6);
        assertThat(lines(DIVISION_BY_ZERO, examples, false)).doesNotContain(1,6);
    }

    @Test
    public void ieeeProofRequiresFiniteOperand() {
        String examples = """
                double finite(double x) { if (Double.isFinite(x)) return 1.0/(x-x); return 0; }
                float narrow(float x) { if (!Float.isFinite(x)) return 0; return 1f/(x-x); }
                double safe(double x) { if (Double.isFinite(x)) return 1.0/(x-x+1.0); return 0; }
                """;
        assertThat(lines(NON_FINITE_ARITHMETIC, examples, true)).containsExactly(1,2);
        assertThat(lines(NON_FINITE_ARITHMETIC, examples, false)).isEmpty();
    }

    @Test
    public void bytecodeWithoutLibrarySources(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        Path file = root.resolve("Lib.java");
        java.nio.file.Files.writeString(file, """
                package external;
                @interface NotNull {}
                @interface Nullable {}
                public abstract class Lib {
                    @Nullable public abstract String getSelection();
                    private final String result = System.getProperty("example");
                    private volatile String changing;
                    private String value;
                    @Nullable public String getValue() { return value; }
                    public void reset() { value=null; }
                    @Nullable public String getBody() { return result; }
                    @Nullable public String getLatest() { return changing; }
                    @Nullable public String poll() { return System.getProperty("example"); }
                    static { if (System.nanoTime() != 0) throw new AssertionError(); }
                    public static int minus(int x) { return x-4; }
                    public static int minus(String x) { return 1; }
                    public static String none() { return null; }
                    public static int maybe(int x) { return x > 0 ? 1 : 0; }
                    public static void take(@NotNull String value) {}
                    public static void take(Integer value) {}
                    @Nullable public static String text(boolean b) { return b ? null : "ok"; }
                }
                """);
        assertThat(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-d", root.toString(), file.toString())).isZero();
        // JarTypeSolver на Windows может удерживать JAR до завершения JVM тестов.
        Path jar = java.nio.file.Files.createDirectories(java.nio.file.Path.of("build", "tmp", "bytecode-test"))
                .resolve("test-library.jar");
        try (JarOutputStream output = new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar))) {
            output.putNextEntry(new java.util.jar.JarEntry("external/Lib.class"));
            java.nio.file.Files.copy(root.resolve("external/Lib.class"), output);
            output.closeEntry();
        }
        Path dir = java.nio.file.Files.createDirectory(root.resolve("client"));
        java.nio.file.Files.writeString(dir.resolve("Client.java"), """
                import external.Lib;
                class Client {
                    int bad() { return 10/Lib.minus(4); }
                    int safe() { return 10/Lib.minus("4"); }
                    int nullValue() { return Lib.none().length(); }
                    int possible(int n) { return 1/Lib.maybe(n); }
                    void args() { Lib.take((String)null); Lib.take((Integer)null); }
                    int maybeNull(boolean b) { return Lib.text(b).length(); }
                    int checked(Lib r) { if(r.getBody()==null)return 0; return r.getBody().length(); }
                    int unchecked(Lib r) { return r.getBody().length(); }
                    int rebound(Lib r, Lib other) { if(r.getBody()==null)return 0; r=other; return r.getBody().length(); }
                    int mutable(Lib r) { if(r.getLatest()==null)return 0; return r.getLatest().length(); }
                    int poll(Lib r) { if(r.poll()==null)return 0; return r.poll().length(); }
                    int guarded(Lib r) { if(r.getValue()!=null)return r.getValue().length(); return 0; }
                    int changed(Lib r) { if(r.getValue()==null)return 0; r.reset(); return r.getValue().length(); }
                    int guardView(Lib v) { if(v.getSelection()==null)return 0; return v.getSelection().length(); }
                    int uncheckedView(Lib v) { return v.getSelection().length(); }
                    int different(Lib r, Lib other) { if(r.getBody()==null)return 0; return other.getBody().length(); }
                    int longBlock(Lib r) { %s return r.getBody().length(); }
                }
                """.formatted(";".repeat(301)));
        List<SourceFile> sources = new ru.akvine.zond.loaders.FileSystemSourceLoader().load(dir,p -> true,List.of(jar),1).sources();
        FlowAnalysis analysis = FlowAnalysis.of(sources);
        assertThat(analysis.findings(Set.of(DIVISION_BY_ZERO,NULL_DEREFERENCE,NULL_ARGUMENT,POSSIBLE_NULL_DEREFERENCE)))
                .extracting(f -> f.finding().node().getBegin().orElseThrow().line)
                .containsExactlyInAnyOrder(3,5,7,8,10,11,12,13,15,17,18,19);
    }

    @Test
    public void immutableEnumLookupNeedsEveryKeyOfTheRightType(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        java.nio.file.Files.writeString(root.resolve("Mode.java"), "enum Mode { A, B }");
        java.nio.file.Files.writeString(root.resolve("Client.java"), """
                import java.util.Map;
                enum Other { A, B }
                class Client {
                    static final Map<Mode, String> all = Map.of(Mode.A, "a", Mode.B, "b");
                    static Map<Mode, String> mutable = Map.of(Mode.A, "a", Mode.B, "b");
                    int ok(Mode key) { String s=all.get(key); return s.length(); }
                    int wrong(Other key) { String s=all.get(key); return s.length(); }
                    int changed(Mode key) { String s=mutable.get(key); return s.length(); }
                    int partial(Mode k) { Map<Mode,String> m = Map.of(Mode.A,"a"); String s=m.get(k); return s.length(); }
                    int entries(Mode k) {
                        Map<Mode,String> m = Map.ofEntries(Map.entry(Mode.B,"b"),Map.entry(Mode.A,"a"));
                        String s=m.get(k); return s.length();
                    }
                    int alias(Mode k, Map<Mode,String> second) {
                        Map<Mode,String> m = Map.of(Mode.A,"a",Mode.B,"b");
                        m=second; String s=m.get(k); return s.length();
                    }
                    int mixed(Mode k) {
                        Map<Object,String> m = Map.of(Mode.A,"a",Other.B,"b");
                        String s=m.get(k); return s.length();
                    }
                }
                """);
        List<SourceFile> sources = new ru.akvine.zond.loaders.FileSystemSourceLoader().load(root,p -> true,List.of(),1).sources();
        NullableDereferenceRule rule = new ru.akvine.zond.rules.logical.NullableDereferenceRule();
        assertThat(sources.stream().flatMap(source -> rule.check(source).stream()))
                .extracting(ru.akvine.zond.models.Violation::line).containsExactlyInAnyOrder(7,8,9,16,20);
    }

    @Test
    public void absoluteFilePathAlwaysContainsPlatformSeparator(@org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        java.nio.file.Files.writeString(root.resolve("Client.java"), """
                import java.io.File;
                class Client {
                    String ok(File f) throws Exception { return f.getCanonicalPath().substring(0,f.getCanonicalPath().lastIndexOf(File.separator)); }
                    String alsoOk(File f) { return f.getAbsolutePath().substring(f.getAbsolutePath().indexOf(File.separatorChar)); }
                    String relative(File f) { return f.getPath().substring(0,f.getPath().lastIndexOf(File.separator)); }
                    String extension(File f) { return f.getAbsolutePath().substring(0,f.getAbsolutePath().lastIndexOf('.')); }
                    String offset(File f) { return f.getAbsolutePath().substring(f.getAbsolutePath().indexOf(File.separator, 5)); }
                }
                """);
        java.nio.file.Files.writeString(root.resolve("Other.java"), """
                package other;
                class File { static final char separatorChar = '!'; }
                class Other {
                    String custom(java.io.File f) {
                        return f.getAbsolutePath().substring(f.getAbsolutePath().indexOf(File.separatorChar));
                    }
                }
                """);
        List<SourceFile> sources=new ru.akvine.zond.loaders.FileSystemSourceLoader().load(root,p -> true,List.of(),1).sources();
        assertThat(FlowAnalysis.of(sources).findings(Set.of(INDEX_OUT_OF_BOUNDS)))
                .extracting(f -> f.finding().node().getBegin().orElseThrow().line).containsExactlyInAnyOrder(5,6,7,5);
    }

    @Test
    public void nestedSourceAndBuilderDefault() {
        assertThat(lines("""
                static class Inner { public int value; }
                static class A { public Inner inner; }
                static class B { public int number; }
                @Mapper interface Convert { @Mapping(source="a.inner.value", target="number") B convert(A a); }
                int mapper(Convert c){ A a=new A(); Inner x=new Inner(); a.inner=x; x.value=0; B b=c.convert(a); return 1/b.number; }
                int ok(Convert c){ A a=new A(); Inner x=new Inner(); a.inner=x; x.value=2; B b=c.convert(a); return 1/b.number; }
                @Builder @Getter static class Settings { @Builder.Default int count=0; }
                int defaults(){ return 1/Settings.builder().build().getCount(); }
                int override(){ return 1/Settings.builder().count(1).build().getCount(); }
                int checked(){ return 1/Objects.checkFromIndexSize(0,1,1); }
                int safe(){ return 1/Long.bitCount(-1L); }
                int bits(){ return 1/Integer.bitCount(0); }
                """)).containsExactly(5,8,10,12);
    }

    @Test
    public void generatedMappersLombokAndLibraryContracts() {
        assertThat(lines("""
                @AllArgsConstructor static class A { public int value; }
                static class B { public int number; }
                @Mapper interface Convert { @Mapping(source="value", target="number") B convert(A v); }
                int mapper(Convert c){ A a=new A(0); B b=c.convert(a); return 1/b.number; }
                int lombok(){ A a=new A(0); return 1/a.value; }
                int libraries(){ return 1/StringUtils.length(null); }
                int guava(){ return 1/Strings.nullToEmpty(null).length(); }
                int safe(){ return 1/Objects.requireNonNullElse(null,2); }
                """)).containsExactly(4,5,6,7);
    }

    @Test
    public void reactiveAndAsync() {
        assertThat(lines("""
                private static Mono<Integer> getMono() { return Mono.just(5); }
                int mono(){ return 10/getMono().map(x -> x-5).block(); }
                int flux(){ return 10/Flux.just(1,2).map(x -> x-2).blockLast(); }
                int future(){ return 10/CompletableFuture.supplyAsync(() -> 7).thenApplyAsync(x -> x-7).join(); }
                int fallback(){ return 1/Mono.empty().switchIfEmpty(Mono.just(0)).block(); }
                int safe(){ return 1/Mono.just(1).defaultIfEmpty(0).block(); }
                """)).containsExactly(2,3,4,5);
    }

    @Test
    public void containerUsesPositiveAndNegativeConditions() {
        String code = """
                interface Policy { int get(); }
                @Service @Profile("prod & !test") @ConditionalOnProperty(name="feature.a",havingValue="true")
                class First implements Policy { public int get(){return 0;} }
                @Service @Profile("test") class Second implements Policy { public int get(){return 1;} }
                @Service class Client {
                    @Autowired Policy policy;
                    int run(){ return 1/policy.get(); }
                }
                """;
        for (String profile : List.of("prod","test")) {
            List<SourceFile> sources = RuleTests.project(Map.of("App.java",code));
            ConfigFile settings = new ru.akvine.zond.models.ConfigFile(java.nio.file.Path.of("application.properties"),
                    List.of(new ru.akvine.zond.models.ConfigProperty("spring.profiles.active",profile,1),
                            new ru.akvine.zond.models.ConfigProperty("feature.a","true",2)));
            ScanContext scan = new ru.akvine.zond.models.ScanContext(java.nio.file.Path.of("."), sources, List.of(settings), List.of());
            ru.akvine.zond.rules.support.SpringConditions.install(List.of(scan));
            assertThat(FlowAnalysis.of(sources).findings(Set.of(DIVISION_BY_ZERO))).hasSize(profile.equals("prod") ? 1 : 0);
        }
    }

    @Test
    public void aopAndRollbackRules() {
        assertThat(RuleTests.lines(new ru.akvine.zond.rules.logical.TransactionalSelfInvocationRule(), """
                class Service {
                    void run() { Service ref=this; ref.save(); }
                    @Transactional void save() {}
                }
                """)).containsExactly(2);
        assertThat(RuleTests.lines(new ru.akvine.zond.rules.logical.TransactionalRollbackForCheckedExceptionRule(), """
                class Service {
                    @Transactional(rollbackFor=java.sql.SQLException.class) public void first() throws java.io.IOException {}
                    @Transactional(rollbackFor=Exception.class) public void second() throws java.io.IOException {}
                    @Transactional(rollbackFor=Exception.class,noRollbackFor=java.io.IOException.class) public void third() throws java.io.IOException {}
                    @Transactional(propagation=Propagation.NOT_SUPPORTED) public void fourth() throws java.io.IOException {}
                }
                """)).containsExactly(2,4);
    }

    @Test
    public void unknownLengthAndMovingLoopBound() {
        assertThat(lines(CONSTANT_CONDITION, """
                boolean unknown(Source s) { long n=s.read().length(); return n>=0; }
                int known(String t) { if(t.length()<0) return 1; return 0; }
                """, true)).containsExactly(2);
        assertThat(lines("""
                int moving() { int i=0, j=10; for(;i<j;i++,j--){} return 1/(i-10); }
                """)).isEmpty();
    }

    @Test
    public void scheduledCallsDoNotApplyWorkerWritesToTheCaller() {
        assertThat(lines("""
                static class Box { int x; }
                @Service static class Worker {
                    @Async public void later(Box b) { b.x=0; }
                    @Async public CompletableFuture<Integer> future(){ return CompletableFuture.completedFuture(0); }
                    public void now(Box b){ b.x=0; }
                }
                int async(Worker w){ Box b=new Box(); b.x=3; w.later(b); return 1/b.x; }
                int joined(Worker w){ return 1/w.future().join(); }
                int sync(Worker w){ Box b=new Box(); b.x=3; w.now(b); return 1/b.x; }
                """)).containsExactly(8,9);
    }

    @Test
    public void securityContextPropagationIsScopedToAnExecutorAndHolder() {
        List<Violation> result = RuleTests.checkProject(new ru.akvine.zond.rules.concurrency.SecurityContextInAsyncRule(),
                Map.of("Config.java", """
                @Configuration class Config {
                    @Bean("wrapped") Executor pool() { return new DelegatingSecurityContextExecutor(other); }
                }
                @Service class Jobs {
                    @Async("wrapped") public void a(){ SecurityContextHolder.getContext(); }
                    @Async("plain") public void b(){ SecurityContextHolder.getContext(); }
                    @Async("wrapped") public void c(){ RequestContextHolder.getRequestAttributes(); }
                    void other(Executor wrapped, Executor raw) {
                        CompletableFuture.runAsync(() -> SecurityContextHolder.getContext(),wrapped);
                        CompletableFuture.runAsync(() -> SecurityContextHolder.getContext(),raw);
                    }
                }
                """));
        assertThat(result).extracting(ru.akvine.zond.models.Violation::line).containsExactly(6,7,10);
    }

    @Test
    public void arrayStoresAndStringPredicatesConstrainIndexes() {
        assertThat(lines(INDEX_OUT_OF_BOUNDS, """
                int array(int[] a,int i,int j){ a[i]=a.length; if(i==j) return a[a[j]]; return 0; }
                int ok(int[] a,int i,int j){ a[i]=0; if(i==j) return a[a[j]]; return 0; }
                char text(String s){ if(s.equals("hello")) return s.charAt(5); return 'x'; }
                char maybe(String s){ if(s.startsWith("hello")) return s.charAt(5); return 'x'; }
                String okSlice(String s){ if(s.equals("hello")) return s.substring(5); return ""; }
                String badSlice(String s){ if(s.equals("hello")) return s.substring(2,6); return ""; }
                """,true)).containsExactly(1,3,6);
    }

    @Test
    public void targetedAnalysisRetainsTransitiveCallersAndIsolatesTheCache() {
        List<SourceFile> sources = RuleTests.project(Map.of("Sample.java","""
                import java.util.Optional;
                class Sample {
                    static int divide(int x) { return 12/x; }
                    static int forward(int x) { return divide(x); }
                    static int use() { return forward(0); }
                    static int unrelated() { return Optional.<Integer>empty().get(); }
                    static int outside() { int[] a={0}; return a[1]; }
                }
                """));
        FlowAnalysis all = FlowAnalysis.of(sources);
        FlowAnalysis division = FlowAnalysis.forRules(sources,SmtOptions.DEFAULT,Set.of(DIVISION_BY_ZERO));
        assertThat(division.findings(Set.of(DIVISION_BY_ZERO))).hasSize(1);
        assertThat(division.findings(Set.of(INDEX_OUT_OF_BOUNDS,EMPTY_OPTIONAL))).isEmpty();
        for (Kind kind : List.of(DIVISION_BY_ZERO,INDEX_OUT_OF_BOUNDS,EMPTY_OPTIONAL)) {
            Set<Kind> kinds = Set.of(kind);
            List<Located> results = FlowAnalysis.forRules(sources,SmtOptions.DEFAULT,kinds).findings(kinds);
            assertThat(results).hasSize(1).containsExactlyElementsOf(all.findings(kinds));
        }
    }

    @Test
    public void conditionalFactoryAndOptionalDependency() {
        ProfileSpecificBeanMissingRule rule = new ru.akvine.zond.rules.logical.ProfileSpecificBeanMissingRule();
        String code = """
                interface Policy {}
                @Configuration class Config {
                    @Bean @ConditionalOnProperty(name="feature.a",havingValue="true")
                    Policy policy() { return new LocalPolicy(); }
                }
                @Service class Consumer {
                    @Autowired Policy policy;
                    @Autowired(required=false) Policy optional;
                }
                """;
        for (String value : List.of("false","true","${FEATURE}")) {
            List<SourceFile> sources = RuleTests.project(Map.of("App.java",code));
            ConfigFile settings = new ru.akvine.zond.models.ConfigFile(java.nio.file.Path.of("application.properties"),
                    List.of(new ru.akvine.zond.models.ConfigProperty("feature.a",value,1)));
            ScanContext scan = new ru.akvine.zond.models.ScanContext(java.nio.file.Path.of("."), sources, List.of(settings), List.of());
            assertThat(rule.checkContext(scan)).extracting(ru.akvine.zond.models.Violation::line)
                    .containsExactlyElementsOf(value.equals("false") ? List.of(7) : List.of());
        }
    }

    @Test
    public void contextInitializationIsLocalToOneTask() {
        List<Violation> findings = RuleTests.checkProject(new ru.akvine.zond.rules.concurrency.SecurityContextInAsyncRule(),
                Map.of("Work.java","""
                class Work {
                    void run(ExecutorService pool) {
                        pool.submit(() -> {
                            SecurityContextHolder.setContext(system);
                            SecurityContextHolder.getContext();
                        });
                        pool.submit(() -> SecurityContextHolder.getContext());
                    }
                }
                """));
        assertThat(findings).extracting(ru.akvine.zond.models.Violation::line).containsExactly(7);
    }
}
