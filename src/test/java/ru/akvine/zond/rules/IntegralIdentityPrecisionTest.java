package ru.akvine.zond.rules;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.rules.logical.DivisionByZeroRule;

import static org.assertj.core.api.Assertions.assertThat;

public class IntegralIdentityPrecisionTest {
    private static final String CODE = """
            import java.util.*;
            class Costs {
                public record Cost(int key, int amount) {}
                public record Explicit(int value) { public int value() { return value + 1; } }
                public record Adjusted(int value) { public Adjusted { value++; } }
                public static int calculate(int x, int y, List<Integer> input) {
                    %s
                }
            }
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            "int step = x | 1; return 100 / (step % step);",
            "if (x == 0) { return 1; } int n = x % x; return 1 / n;",
            "Cost item = new Cost(y, x); return 42 / (item.amount() - x);",
            "Cost item = new Cost(x, y); Cost alias = item; int n = alias.key(); return 1 / (n - x);",
            "Set<Integer> set = new HashSet<>(); set.add(x); set.add(x); return 1 / (set.size()-1);",
            "Set<Integer> set = new LinkedHashSet<>(); set.add(y); set.add(y); set.add(y); int n = set.size(); return 1/(n-1);",
            "String s = String.valueOf(x); return 100 / (s.length()-s.length());",
            "String s = String.valueOf(x); int len = s.length(); return 1 / (s.length() - len);",
            "String msg = \"code=\" + x; return 1 / (msg.substring(1, 4).length()-3);",
            "int a = 1; for (int i=0; i<5; i++) { a*=2; } return 3 / (a - 32);",
            "long a = 7; for (int i=7; i>1; i-=2) { a*=-3; } return (int)(1L / (a + 189));",
            "int a = 1; for (int i=0; i<1000000000; i++) { a*=2; } return 1 / a;",
            "if (x < 0 || x > 32) { return 1; } return 1 / (Math.min(x, x)-x);",
            "return 1 / (Math.max(y, y)-y);",
            "return 1 / (Integer.compare(y, y));"
    })
    public void equalIntegralValuesCanCancelThroughHelpers(String body) {
        assertThat(RuleTests.lines(new DivisionByZeroRule(), CODE.formatted(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "int step = x | 1; return 100 / (step % step + 1);",
            "if (y == 0) { return 1; } return 3 / (x % y);",
            "Cost item = new Cost(y, x); x++; return 42 / (item.amount() - x);",
            "Cost item = new Cost(y, x); item = new Cost(x,y); return 1 / (item.amount() - x);",
            "Cost item = new Cost(x, y); return 42 / (item.amount() - x);",
            "Adjusted item = new Adjusted(y); return 42 / (item.value()-y);",
            "Explicit item = new Explicit(y); return 42 / (item.value()-y);",
            "Set<Integer> set = new HashSet<>(); set.add(x); set.add(y); return 1 / (set.size()-1);",
            "Set<Integer> set = new HashSet<>(); set.add(x); x++; set.add(x); return 1 / (set.size()-1);",
            "Set<Integer> set = new HashSet<>(); set.add(x); set.clear(); set.add(y); set.remove(y); return 1/(set.size()-1);",
            "Set<Integer> set = new HashSet<>(); set.add(x); set.add(x); mutate(set); return 1 / (set.size()-1);",
            "String s = String.valueOf(x); String t = String.valueOf(y); return 2 / (s.length()-t.length());",
            "String s = String.valueOf(x); int n=s.length(); s += \"x\"; return 1/(s.length()-n);",
            "String msg = \"code=\" + x; return 1 / (msg.substring(1, 4).length()-4);",
            "int a = 1; for (int i=0; i<5; i++) { if(i==2){break;} a*=2; } return 3 / (a - 32);",
            "int a = 1; for(int i=0;i<5;i++){a *= i;} return 1 / (a - 32);",
            "int a = 1; for(int i=0;i<5;i++){a *= 2;} return 1 / (a - 16);",
            "return 1 / (Math.min(x, y)-x);",
            "return 1 / (Math.max(y++, y)-y+7);",
            "return 1 / Integer.compare(y, x);"
    })
    public void doesNotAssumeEqualityAfterMutationOrForDifferentArguments(String body) {
        assertThat(RuleTests.lines(new DivisionByZeroRule(), CODE.formatted(body))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String s=String.valueOf(x); String t=s; int n=s.length()-t.length(); return 4/n;",
            "String s=String.valueOf(x); String t=s; String u=t; return 4/(s.length()-u.length());",
            "int z=x & 63; return 3/(Math.max(0,z)-z);",
            "int z=x & 63; return 3/(Math.min(z,63)-z);",
            "if (x<y) { return 1; } return 3/(Math.max(x,y)-x);",
            "if (x<y) { return 1; } return 3/(StrictMath.min(x,y)-y);",
            "int a = 2; for(int i=1;i<=5;i+=2){ a = a * 3; } return 1/(a-54);",
            "int a = 3; for(int i=1;i<=3;i++){ a = 5 * a; } return 1/(a-375);",
            "int a = 4; for(int i=0;i<5;i++){ a = a + i; } return 1/(a-14);",
            "int a = 9; for(int i=0;i<3;i++){ a = a - 2; } return 1/(a-3);",
            "Set<Integer> set=new TreeSet<>(); set.add(x); set.add(x); return 5/(set.size()-1);",
            "Map<String, Integer> map = new HashMap<>(); String key = String.valueOf(x); map.put(key,x); map.put(key, y); return 3/(map.size()-1);"
    })
    public void equalitiesSurviveEquivalentRewrites(String body) {
        assertThat(RuleTests.lines(new DivisionByZeroRule(), CODE.formatted(body))).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "String s=String.valueOf(x); String t=s; s += \"a\"; return 4/(s.length()-t.length());",
            "String s=String.valueOf(x); String t=s; t += \"a\"; return 4/(s.length()-t.length());",
            "String s=String.valueOf(x); String t=s; if (x==0){ t=\"abc\"; } return 1/(s.length()-t.length());",
            "int z=x & 63; return 3/(Math.max(15,z)-z);",
            "int z=x & 63; return 3/(Math.min(z,62)-z);",
            "int z=x & 63; return 3/(example.Math.max(0,z)-z);",
            "if (x<y) { return 1; } return 3/(Math.max(x,y)-y);",
            "int a = 8; for(int i=0;i<3;i++){ a = 10 - a; } return 1/(a+22);",
            "int a = 1; for(int i=0;i<3;i++){ a = y * 2; } return 1/(a-8);",
            "int a = 1; for(int i=0;i<3;i++){ a = a * (i+1); } return 1/(a-8);",
            "Set<Integer> set=new TreeSet<>(); set.add(x); set.add(y); return 5/(set.size()-1);",
            "Set<Integer> set=new TreeSet<>(comparison); set.add(x); set.add(x); return 5/(set.size()-1);",
            "Set<Integer> set=new app.HashSet<>(); set.add(x); set.add(x); return 5/(set.size()-1);",
            "Set<Integer> set=new HashSet<>(); set.add(x); set.add(3); return 5/(set.size()-1);",
            "Map<String, Integer> map=new HashMap<>(); String k=String.valueOf(x); map.put(k,x); map.put(\"new\",y); return 3/(map.size()-1);"
    })
    public void aDifferentKeyOperationOrAssignmentStopsTheProof(String body) {
        assertThat(RuleTests.lines(new DivisionByZeroRule(), CODE.formatted(body))).isEmpty();
    }
}
