package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.akvine.zond.enums.Confidence;
import ru.akvine.zond.models.Violation;
import ru.akvine.zond.rules.performance.ShrinkingCopyRule;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class ShrinkingCopyPrecisionTest {
    private static final String PROGRAM = """
            import java.util.*;
            import static java.util.Arrays.copyOfRange;
            class Tokenizer {
                public void parse(String s, int[] numbers, List<Integer> ids, StringBuilder out, StringBuffer text) {
                    %s
                }
                private String drop(String value) { return value.substring(1); }
                public static int[] tail(int[] source) {
                    int old = source.length;
                    return Arrays.copyOfRange(source, 1, old);
                }
            }
            """;

    public static List<Violation> scan(String code) {
        return RuleTests.check(new ShrinkingCopyRule(), PROGRAM.formatted(code));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "while(!s.isEmpty()){s=s.substring(1);}",
            "while(s.length()>3){String previous=s; s=previous.substring(2,previous.length()-1);}",
            "while(s.length()>1){String next=s.substring(0,s.length()-1); s=next;}",
            "while(s.length()>1){s=drop(s);}",
            "while(numbers.length>1){numbers=Arrays.copyOf(numbers,numbers.length-1);}",
            "while(numbers.length>2){numbers=copyOfRange(numbers,1,numbers.length-1);}",
            "while(numbers.length>1){numbers=tail(numbers);}",
            "while(!ids.isEmpty()){ids=List.copyOf(ids.subList(1,ids.size()));}",
            "while(ids.size()>1){ids=new ArrayList<>(ids.subList(0,ids.size()-1));}",
            "while(out.length()>0){out.deleteCharAt(0);}",
            "while(text.length()>1){text.delete(0,2);}"
    })
    public void detectsSmallCutsWithGrowingCumulativeTransfer(String code) {
        assertThat(scan(code)).singleElement().satisfies(issue -> {
            assertThat(issue.message()).contains("O(N²)");
            assertThat(issue.ruleCode()).isEqualTo("jr:1309");
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "while(s.length()>4){s=s.substring(s.length()/2);}",
            "while(s.length()>4){s=s.substring(0,4);}",
            "while(s.length()>4){s=s.substring(s.length()-4);}",
            "while(s.length()>4){s=s.substring(0);break;}",
            "while(s.length()>4){s=s.substring(1);return;}",
            "while(numbers.length>4){numbers=Arrays.copyOfRange(numbers,numbers.length/2,numbers.length);}",
            "while(numbers.length>4){numbers=Arrays.copyOf(numbers,4);}",
            "while(numbers.length>4){numbers=Arrays.copyOfRange(numbers,1,numbers.length+1);}",
            "while(ids.size()>1){ids=ids.subList(1,ids.size());}",
            "while(ids.size()>1){ids=List.copyOf(ids.subList(0,ids.size()/2));}",
            "while(out.length()>0){out.deleteCharAt(out.length()-1);}",
            "while(out.length()>0){out.delete(0,out.length());}",
            "int[] few=new int[5]; while(few.length>0){few=Arrays.copyOf(few,few.length-1);}",
            "String token = \"abc\"; while(!token.isEmpty()){token=token.substring(1);}",
            "int i=0; while(i<100 && s.length()>1){if(i<4){s=s.substring(1);}i++;}",
            "for(int i=0;i<5;i++){if(s.length()>1){s=s.substring(1);}}"
    })
    public void ignoresViewsFixedWindowsBoundedCutsAndGeometricDecay(String code) {
        assertThat(scan(code)).isEmpty();
    }

    @Test
    public void extractingDelimitedFragmentsDependsOnInputDistribution() {
        assertThat(scan("while(s.contains(\"/\")){int end=s.indexOf('/');s=s.substring(end+1);}"))
                .singleElement().satisfies(issue -> {
                    assertThat(issue.confidence()).isEqualTo(Confidence.SUSPICION);
                    assertThat(issue.message()).contains("разделителях");
                });
    }

    @Test
    public void resettingCounterInConditionDoesNotProveSmallPrefix() {
        String loop = "int i=0; while(i<100 && (i=0)==0 && s.length()>1){if(i<4){s=s.substring(1);} i++;}";
        assertThat(scan(loop)).hasSize(1);
    }

    @Test
    public void reverseCounterCanOverflowEvenIfTheUsualInputSizesNeverCopy() {
        int n = Integer.MIN_VALUE;
        int visits = 0;
        int length = 0;
        for (int i = n - 1; i >= 0; i--) {
            if (length >= n) {
                length++;
            }
            if (++visits > 32) {
                break;
            }
        }
        assertThat(length).isEqualTo(33);
        String code = """
                import java.util.Arrays;
                class Buffer {
                    public int[] build(int n) {
                        int[] a = new int[0];
                        for(int i=n-1; i>=0; i--) {
                            if(a.length>=n) { a=Arrays.copyOf(a, a.length+1); }
                        }
                        return a;
                    }
                }
                """;
        assertThat(RuleTests.lines(new ru.akvine.zond.rules.performance.RepeatedGrowthCopyRule(), code))
                .containsExactly(6);
    }
}
