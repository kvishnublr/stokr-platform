package com.stokr.core.model;

public enum Side {
    BUY(1), SELL(-1);

    public final int sign;

    Side(int sign) { this.sign = sign; }

    public Side opposite() { return this == BUY ? SELL : BUY; }
}
