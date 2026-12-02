package com.stokr.core.model;

/** One option leg of a trade; {@code quantity} is in units (lots x lot size). */
public record Leg(Contract contract, Side side, int quantity) {

    public static Leg option(Contract contract, Side side, int quantity) {
        return new Leg(contract, side, quantity);
    }

    public String label() {
        return side + " " + quantity + " " + contract;
    }
}
