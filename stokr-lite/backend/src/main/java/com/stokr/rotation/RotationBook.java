package com.stokr.rotation;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** Paper book of the month-end NIFTYBEES rotation. */
public class RotationBook {

    public double capital;
    public double qty;
    public LocalDate buyDate, sellDate;
    public double buyPrice;
    public LocalDate lastDay;
    public List<Trade> trades = new ArrayList<>();

    public record Trade(LocalDate buyDate, double buyPrice, LocalDate sellDate, double sellPrice, double qty, double charges,
                        double netPnl, double liquidAlternative) {
    }
}
