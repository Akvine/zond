package ru.akvine.zond.rules;

import org.junit.jupiter.api.Test;
import ru.akvine.zond.rules.concurrency.BalanceCheckOutsideAtomicUpdateRule;
import ru.akvine.zond.rules.logical.AmountDistributionRemainderRule;
import ru.akvine.zond.rules.logical.InconsistentRoundingModeRule;
import ru.akvine.zond.rules.logical.InvalidStateTransitionRule;
import ru.akvine.zond.rules.logical.MoneyCurrencyMismatchRule;
import ru.akvine.zond.rules.logical.NegativeAmountNotHandledRule;
import ru.akvine.zond.rules.logical.PercentageScaleMismatchRule;
import ru.akvine.zond.rules.logical.PrematureRoundingRule;

import static ru.akvine.zond.rules.EnterpriseSamples.verify;

class EnterpriseFinanceRulesTest {
    @Test
    public void moneyCurrencyMismatch() {
        verify(new MoneyCurrencyMismatchRule(), """
                class S { void run(){ var x=Money.of(2,"USD"); var y=Money.of(10,"EUR"); x.add(y); } }
                """, """
                class S { void run(){ var x=Money.of(2,"USD"); var y=Money.of(10,"USD"); x.add(y); } }
                """);
    }

    @Test
    public void prematureRounding() {
        verify(new PrematureRoundingRule(), """
                class S { void run(BigDecimal amount){ amount.setScale(2,RoundingMode.DOWN).multiply(n); } }
                """, """
                class S { void run(BigDecimal amount){ amount.multiply(n).setScale(2,RoundingMode.DOWN); } }
                """);
    }

    @Test
    public void inconsistentRoundingMode() {
        verify(new InconsistentRoundingModeRule(), """
                class S { void run(BigDecimal amount){ var x=amount.setScale(2,RoundingMode.UP); var y=amount.setScale(2,RoundingMode.DOWN); } }
                """, """
                class S { void run(BigDecimal amount){ var x=amount.setScale(2,RoundingMode.UP); var y=amount.setScale(2,RoundingMode.UP); } }
                """);
    }

    @Test
    public void percentageScaleMismatch() {
        verify(new PercentageScaleMismatchRule(), """
                class S { BigDecimal fee(BigDecimal amount){ BigDecimal taxPercent=new BigDecimal("15"); return amount.multiply(taxPercent); } }
                """, """
                class S { BigDecimal fee(BigDecimal amount){ BigDecimal taxPercent=new BigDecimal("0.15"); return amount.multiply(taxPercent); } }
                """);
    }

    @Test
    public void amountDistributionRemainder() {
        verify(new AmountDistributionRemainderRule(), """
                class S { void distribute(){ BigDecimal amount=new BigDecimal("100.00"); BigDecimal part=amount.divide(BigDecimal.valueOf(3),2,RoundingMode.DOWN); for(int i=0;i<3;i++){ transfer(part); } } }
                """, """
                class S { void distribute(){ BigDecimal amount=new BigDecimal("99.99"); BigDecimal part=amount.divide(BigDecimal.valueOf(3),2,RoundingMode.DOWN); for(int i=0;i<3;i++){ transfer(part); } } }
                """);
    }

    @Test
    public void negativeAmountNotHandled() {
        verify(new NegativeAmountNotHandledRule(), """
                class S { void transfer(@Positive BigDecimal amount){} void run(){transfer(new BigDecimal("-1"));} }
                """, """
                class S { void transfer(@Positive BigDecimal amount){} void run(){transfer(new BigDecimal("1"));} }
                """);
    }

    @Test
    public void balanceCheckOutsideAtomicUpdate() {
        verify(new BalanceCheckOutsideAtomicUpdateRule(), """
                @Entity class Account { BigDecimal balance; } class S { void run(Account a){ if(a.getBalance().compareTo(sum)>=0) a.setBalance(a.getBalance().subtract(sum)); } }
                """, """
                @Entity class Account { @Version long version; BigDecimal balance; } class S { void run(Account a){ if(a.getBalance().compareTo(sum)>=0) a.setBalance(a.getBalance().subtract(sum)); } }
                """);
    }

    @Test
    public void invalidStateTransition() {
        verify(new InvalidStateTransitionRule(), """
                class S { @AllowedTransition(from="NEW",to="PAID") void run(Order order){ if(order.getStatus()==Status.NEW) order.setStatus(Status.DONE); } }
                """, """
                class S { @AllowedTransition(from="NEW",to="PAID") void run(Order order){ if(order.getStatus()==Status.NEW) order.setStatus(Status.PAID); } }
                """);
    }
}
