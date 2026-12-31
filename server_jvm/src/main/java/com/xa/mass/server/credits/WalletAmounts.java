package com.xa.mass.server.credits;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.xa.mass.server.credits.PlatformWallet.points;
import static java.math.BigDecimal.ZERO;

/** Fold each account/day before combining users. Discrepancy counts never cancel. */
final class WalletAmounts {
    BigDecimal opening=ZERO, closing=ZERO, in=ZERO, out=ZERO;
    BigDecimal receiptIn=ZERO, receiptOut=ZERO;
    BigDecimal outsideFinish=ZERO, outsidePosting=ZERO;
    final Map<String,BigDecimal> sources=new LinkedHashMap<>();
    Set<LocalDate> discrepancies=Set.of();
    boolean broken, missingActivity;

    void source(String name,BigDecimal amount) {
        sources.merge(name,amount,BigDecimal::add);
        if (amount.signum()>0) receiptIn=receiptIn.add(amount);
        else receiptOut=receiptOut.subtract(amount);
    }

    void finish(LocalDate date,boolean complete) {
        if (broken || opening.add(in).subtract(out).compareTo(closing)!=0 ||
                in.compareTo(receiptIn)!=0 || complete && out.compareTo(receiptOut)!=0)
            discrepancies=Set.of(date);
    }

    void add(WalletAmounts part) {
        in=in.add(part.in);
        out=out.add(part.out);
        receiptIn=receiptIn.add(part.receiptIn);
        receiptOut=receiptOut.add(part.receiptOut);
        outsideFinish=outsideFinish.add(part.outsideFinish);
        outsidePosting=outsidePosting.add(part.outsidePosting);
        part.sources.forEach((k,v)->sources.merge(k,v,BigDecimal::add));
        broken|=part.broken;
        missingActivity|=part.missingActivity;
        if (!part.discrepancies.isEmpty()) {
            if (discrepancies.isEmpty()) discrepancies=new HashSet<>();
            discrepancies.addAll(part.discrepancies);
        }
    }

    WalletReconciliation.Amounts result(boolean complete) {
        var rows=new LinkedHashMap<String,String>();
        sources.forEach((k,v)->rows.put(k,points(v)));
        var expected=complete && opening!=null ? opening.add(receiptIn).subtract(receiptOut) : null;
        return new WalletReconciliation.Amounts(opening==null ? null : points(opening),
                missingActivity ? null : points(in),missingActivity ? null : points(out),closing==null ? null : points(closing),rows,
                missingActivity ? null : points(in.subtract(receiptIn)),complete && !missingActivity ? points(out.subtract(receiptOut)) : null,
                expected==null ? null : points(expected),expected==null || closing==null ? null : points(closing.subtract(expected)),
                complete ? points(outsideFinish) : null,complete ? points(outsidePosting) : null,
                discrepancies.size(),broken);
    }
}
