package com.ameya.invoicetracker.service;

/**
 * Writes an amount the way the invoice itself writes it.
 *
 * The currency word and the fraction word are taken from the source invoice's own sentence, never
 * assumed, so a EUR or GBP invoice keeps its own convention:
 *
 *   31030.40  +  "USD "  +  " CENT Only."   ->  USD Thirty One Thousand Thirty and Forty CENT Only.
 *      912.50 +  "USD "  +  " CENT Only."   ->  USD Nine Hundred Twelve and Fifty CENT Only.
 *
 * Tally separates every word with a space — no hyphens, and no "and" before the tens.
 */
class AmountInWords {

    private static final String[] ONES = {
            "", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine", "Ten",
            "Eleven", "Twelve", "Thirteen", "Fourteen", "Fifteen", "Sixteen", "Seventeen",
            "Eighteen", "Nineteen" };
    private static final String[] TENS = {
            "", "", "Twenty", "Thirty", "Forty", "Fifty", "Sixty", "Seventy", "Eighty", "Ninety" };

    /** The full sentence, using the prefix and suffix lifted from the source invoice. */
    static String sentence(double amount, String prefix, String suffix) {
        long whole = (long) Math.floor(Math.round(amount * 100) / 100.0);
        int fraction = (int) Math.round(amount * 100 - whole * 100);
        String head = (prefix == null ? "" : prefix) + words(whole);
        if (fraction == 0) return (head + " Only.").replaceAll("\\s+", " ").trim();
        String tail = suffix == null ? " Only." : suffix;
        return (head + " and " + words(fraction) + tail).replaceAll("\\s+", " ").trim();
    }

    /** International scale, which is what an export invoice in a foreign currency uses. */
    static String words(long n) {
        if (n == 0) return "Zero";
        StringBuilder sb = new StringBuilder();
        append(sb, n / 1_000_000_000L, "Billion");
        n %= 1_000_000_000L;
        append(sb, n / 1_000_000L, "Million");
        n %= 1_000_000L;
        append(sb, n / 1_000L, "Thousand");
        n %= 1_000L;
        append(sb, n, null);
        return sb.toString().trim().replaceAll("\\s+", " ");
    }

    private static void append(StringBuilder sb, long value, String scale) {
        if (value == 0) return;
        sb.append(upToThreeDigits((int) value));
        if (scale != null) sb.append(' ').append(scale);
        sb.append(' ');
    }

    private static String upToThreeDigits(int n) {
        StringBuilder sb = new StringBuilder();
        if (n >= 100) { sb.append(ONES[n / 100]).append(" Hundred "); n %= 100; }
        if (n >= 20) { sb.append(TENS[n / 10]).append(' '); n %= 10; }
        if (n > 0) sb.append(ONES[n]).append(' ');
        return sb.toString();
    }
}
