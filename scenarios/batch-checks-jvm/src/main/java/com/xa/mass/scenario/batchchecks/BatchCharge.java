package com.xa.mass.scenario.batchchecks;

/** Per-seed pricing in integer millionths of USD, fixed when the Task is created. */
public record BatchCharge(String source, String taskId, String checkId, long unitPrice, long quantity) {
    static final long MAX_MICROS = 9_007_199_254_740_991L;
    public BatchCharge {
        if (!BatchCheckTaskService.PROJECT.equals(source) || taskId == null || taskId.isBlank()
                || taskId.length() > 256 || checkId == null || checkId.isBlank() || checkId.length() > 128
                || unitPrice < 1 || unitPrice > MAX_MICROS || quantity < 1 || quantity > MAX_MICROS / unitPrice)
            throw new IllegalArgumentException("Invalid Batch Checks charge");
    }

    public long amount() { return unitPrice * quantity; }
    public String unitPriceUsd() { return usd(unitPrice); }

    public static String usd(long micros) {
        return java.math.BigDecimal.valueOf(micros,6).stripTrailingZeros().toPlainString();
    }
    public static long micros(String usd) {
        if(usd==null || !usd.matches("(0|[1-9][0-9]{0,9})([.][0-9]{1,6})?"))
            throw new IllegalArgumentException("Expected a positive USD decimal with at most six places");
        long units=new java.math.BigDecimal(usd).movePointRight(6).longValueExact();
        if(units<=0 || units>MAX_MICROS) throw new IllegalArgumentException("USD amount out of bounds");
        return units;
    }
}
