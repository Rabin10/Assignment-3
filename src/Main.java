import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class Main {
    public static void main(String[] args) {
        Locale.setDefault(Locale.US);

        List<PriceBar> history = SampleData.sampleBars();

        TradingBot bot = new TradingBot(
                new MovingAverageRsiStrategy(5, 12, 55, 45),
                new RiskRules(0.02, 0.04),
                10000.0
        );

        TradingReport report = bot.run(history);
        report.print();
    }

    private record PriceBar(LocalDate date, double open, double high, double low, double close) {
    }

    private record Trade(LocalDate entryDate, LocalDate exitDate, double entryPrice, double exitPrice,
                         int quantity, double profitLoss, String reason) {
        @Override
        public String toString() {
            return String.format(
                    "Trade %s -> %s | qty=%d | entry=%.2f exit=%.2f | PnL=%+.2f | %s",
                    entryDate, exitDate, quantity, entryPrice, exitPrice, profitLoss, reason
            );
        }
    }

    private record TradingReport(double startingCash, double endingCash, List<Trade> trades,
                                 List<Double> equityCurve) {
        void print() {
            System.out.println("--- Trading Bot Report ---");
            System.out.printf("Starting cash: $%.2f%n", startingCash);
            System.out.printf("Ending cash:   $%.2f%n", endingCash);
            System.out.printf("PnL:           $%.2f%n", endingCash - startingCash);
            System.out.println("Trades:        " + trades.size());
            System.out.println("Equity points: " + equityCurve.size());
            System.out.println();
            trades.forEach(System.out::println);
        }
    }

    private static class TradingBot {
        private final Strategy strategy;
        private final RiskRules riskRules;
        private final double startingCash;

        TradingBot(Strategy strategy, RiskRules riskRules, double startingCash) {
            this.strategy = strategy;
            this.riskRules = riskRules;
            this.startingCash = startingCash;
        }

        TradingReport run(List<PriceBar> history) {
            double cash = startingCash;
            Position position = null;
            List<Trade> trades = new ArrayList<>();
            List<Double> equityCurve = new ArrayList<>();

            for (int i = 0; i < history.size(); i++) {
                PriceBar bar = history.get(i);
                double equity = cash + (position == null ? 0.0 : position.marketValue(bar.close));
                equityCurve.add(equity);

                if (position != null) {
                    ExitSignal exitSignal = riskRules.shouldExit(position, bar);
                    if (exitSignal.exit) {
                        Trade trade = position.close(bar.date, exitSignal.exitPrice, exitSignal.reason);
                        cash += trade.exitPrice() * trade.quantity();
                        trades.add(trade);
                        position = null;
                        continue;
                    }
                }

                if (position == null) {
                    if (strategy.shouldEnter(history, i)) {
                        double entryPrice = bar.close;
                        int quantity = riskRules.positionSize(cash, entryPrice);
                        if (quantity > 0) {
                            cash -= entryPrice * quantity;
                            position = new Position(bar.date, entryPrice, quantity);
                        }
                    }
                } else if (strategy.shouldExit(history, i)) {
                    Trade trade = position.close(bar.date, bar.close, "strategy exit");
                    cash += trade.exitPrice() * trade.quantity();
                    trades.add(trade);
                    position = null;
                }
            }

            if (position != null) {
                PriceBar last = history.get(history.size() - 1);
                Trade trade = position.close(last.date, last.close, "final liquidation");
                cash += trade.exitPrice() * trade.quantity();
                trades.add(trade);
            }

            return new TradingReport(startingCash, cash, trades, equityCurve);
        }
    }

    private interface Strategy {
        boolean shouldEnter(List<PriceBar> history, int index);

        boolean shouldExit(List<PriceBar> history, int index);
    }

    private static class MovingAverageRsiStrategy implements Strategy {
        private final int shortWindow;
        private final int longWindow;
        private final int rsiPeriod;
        private final double enterThreshold;
        private final double exitThreshold;

        MovingAverageRsiStrategy(int shortWindow, int longWindow, double enterThreshold, double exitThreshold) {
            this.shortWindow = shortWindow;
            this.longWindow = longWindow;
            this.rsiPeriod = Math.max(shortWindow, 5);
            this.enterThreshold = enterThreshold;
            this.exitThreshold = exitThreshold;
        }

        @Override
        public boolean shouldEnter(List<PriceBar> history, int index) {
            if (index < longWindow - 1) {
                return false;
            }
            double shortAvg = Indicators.simpleMovingAverage(history, index, shortWindow);
            double longAvg = Indicators.simpleMovingAverage(history, index, longWindow);
            double rsi = Indicators.rsi(history, index, rsiPeriod);
            return shortAvg > longAvg && rsi >= enterThreshold;
        }

        @Override
        public boolean shouldExit(List<PriceBar> history, int index) {
            if (index < longWindow - 1) {
                return false;
            }
            double shortAvg = Indicators.simpleMovingAverage(history, index, shortWindow);
            double longAvg = Indicators.simpleMovingAverage(history, index, longWindow);
            double rsi = Indicators.rsi(history, index, rsiPeriod);
            return shortAvg < longAvg || rsi <= exitThreshold;
        }
    }

    private static class RiskRules {
        private final double stopLoss;
        private final double takeProfit;

        RiskRules(double stopLoss, double takeProfit) {
            this.stopLoss = stopLoss;
            this.takeProfit = takeProfit;
        }

        int positionSize(double cash, double price) {
            double allocation = cash * 0.5;
            return (int) Math.floor(allocation / price);
        }

        ExitSignal shouldExit(Position position, PriceBar bar) {
            double change = (bar.close - position.entryPrice) / position.entryPrice;
            if (change <= -stopLoss) {
                return new ExitSignal(true, bar.close, "stop loss");
            }
            if (change >= takeProfit) {
                return new ExitSignal(true, bar.close, "take profit");
            }
            return new ExitSignal(false, bar.close, "");
        }
    }

    private record ExitSignal(boolean exit, double exitPrice, String reason) {
    }

    private static class Position {
        private final LocalDate entryDate;
        private final double entryPrice;
        private final int quantity;

        Position(LocalDate entryDate, double entryPrice, int quantity) {
            this.entryDate = entryDate;
            this.entryPrice = entryPrice;
            this.quantity = quantity;
        }

        double marketValue(double price) {
            return price * quantity;
        }

        Trade close(LocalDate exitDate, double exitPrice, String reason) {
            double pnl = (exitPrice - entryPrice) * quantity;
            return new Trade(entryDate, exitDate, entryPrice, exitPrice, quantity, pnl, reason);
        }
    }

    private static class Indicators {
        static double simpleMovingAverage(List<PriceBar> history, int index, int window) {
            int start = index - window + 1;
            double total = 0.0;
            for (int i = start; i <= index; i++) {
                total += history.get(i).close;
            }
            return total / window;
        }

        static double rsi(List<PriceBar> history, int index, int period) {
            if (index < period) {
                return 50.0;
            }
            double gains = 0.0;
            double losses = 0.0;
            for (int i = index - period + 1; i <= index; i++) {
                double change = history.get(i).close - history.get(i - 1).close;
                if (change >= 0) {
                    gains += change;
                } else {
                    losses -= change;
                }
            }
            if (losses == 0.0) {
                return 100.0;
            }
            double rs = gains / losses;
            return 100.0 - (100.0 / (1.0 + rs));
        }
    }

    private static class SampleData {
        static List<PriceBar> sampleBars() {
            List<PriceBar> bars = new ArrayList<>();
            LocalDate start = LocalDate.now().minusDays(30);
            double price = 100.0;
            double[] changes = {
                    0.5, 0.8, -0.3, 0.2, 0.4, -0.6, 1.2, 0.9, -0.4, 0.7,
                    0.3, -0.8, -0.6, 0.5, 1.0, -0.2, 0.6, -0.7, 0.9, -0.1,
                    0.4, 0.2, -0.5, 0.8, 0.3, -0.9, 0.6, 0.5, -0.4, 0.7
            };
            for (int i = 0; i < changes.length; i++) {
                double open = price;
                price = Math.max(1.0, price + changes[i]);
                double close = price;
                double high = Math.max(open, close) + 0.4;
                double low = Math.min(open, close) - 0.4;
                bars.add(new PriceBar(start.plusDays(i), open, high, low, close));
            }
            return bars;
        }
    }
}
