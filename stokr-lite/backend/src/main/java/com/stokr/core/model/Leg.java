package com.stokr.core.model;

/**
 * One leg of a trade: either an option {@code contract} or a cash {@code equitySymbol}.
 * {@code quantity} is in units (shares, or lots × lot size for options).
 */
public record Leg(Contract contract, String equitySymbol, Side side, int quantity) {

    public static Leg option(Contract contract, Side side, int quantity) {
        return new Leg(contract, null, side, quantity);
    }

    public static Leg equity(String symbol, Side side, int quantity) {
        return new Leg(null, symbol, side, quantity);
    }

    public boolean isOption() { return contract != null; }

    public String key() {
        return isOption() ? contract.key() : "EQ|" + equitySymbol;
    }

    public String label() {
        return side + " " + quantity + " " + (isOption() ? contract.toString() : equitySymbol);
    }
}
