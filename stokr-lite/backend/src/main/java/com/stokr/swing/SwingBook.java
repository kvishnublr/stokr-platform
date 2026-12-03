package com.stokr.swing;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** The swing portfolio: cash, open positions, orders for the next session and closed trades. Plain data (stored as JSON). */
public class SwingBook {

    public double cash;
    public double startCapital;
    public LocalDate lastDay;
    public List<Position> positions = new ArrayList<>();
    public List<StockSeries.Order> orders = new ArrayList<>();
    public List<Trade> closed = new ArrayList<>();
    public List<EquityPoint> equity = new ArrayList<>();

    public SwingBook() {
    }

    public SwingBook(double capital, LocalDate start) {
        cash = capital;
        startCapital = capital;
        lastDay = start;
    }

    public static class Position {
        public String symbol;
        public LocalDate entryDate;
        public double entry, qty, stop, initialStop, highestClose, buyCharges, lastClose;
    }

    public record Trade(String symbol, LocalDate entryDate, double entry, LocalDate exitDate, double exit, double qty,
                        double initialStop, String exitReason, double charges, double netPnl, double rMultiple, int days) {
    }

    public record EquityPoint(LocalDate day, double equity, double cash, int positions) {
    }

    public double equity() {
        double e = cash;
        for (Position p : positions) e += p.qty * p.lastClose;
        return e;
    }
}
