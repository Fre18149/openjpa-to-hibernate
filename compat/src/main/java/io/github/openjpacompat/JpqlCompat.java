package io.github.openjpacompat;

/** JPQL differences between OpenJPA and Hibernate that can be fixed by rewriting the query text. */
public final class JpqlCompat {

    private JpqlCompat() {
    }

    /**
     * OpenJPA accepts JDBC-style "?" parameters in JPQL; Hibernate 5.3+ does not.
     * Rewrites them to ?1, ?2, ... in order (string literals are left alone). Queries that already
     * use numbered parameters are returned unchanged.
     */
    public static String rewritePositional(String jpql) {
        if (jpql == null || jpql.indexOf('?') < 0) {
            return jpql;
        }
        boolean plain = false;
        boolean inString = false;
        for (int i = 0; i < jpql.length(); i++) {
            char c = jpql.charAt(i);
            if (c == '\'') {
                inString = !inString;
            } else if (!inString && c == '?') {
                boolean numbered = i + 1 < jpql.length() && Character.isDigit(jpql.charAt(i + 1));
                if (numbered) {
                    return jpql;
                }
                plain = true;
            }
        }
        if (!plain) {
            return jpql;
        }
        StringBuilder sb = new StringBuilder(jpql.length() + 8);
        int n = 0;
        inString = false;
        for (int i = 0; i < jpql.length(); i++) {
            char c = jpql.charAt(i);
            if (c == '\'') {
                inString = !inString;
            }
            sb.append(c);
            if (!inString && c == '?') {
                sb.append(++n);
            }
        }
        return sb.toString();
    }
}
