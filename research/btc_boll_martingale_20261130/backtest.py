"""Causal Bollinger features and a single-position perpetual replay."""

import numpy as np
import pandas as pd
from numba import njit, prange

BAR_MS = 900_000
BARS_PER_DAY = 96
STARTING_EQUITY = 100_000.0
MARKET_COLUMNS = [
    "open", "high", "low", "close", "mark_open", "mark_high", "mark_low",
    "mark_close", "funding_rate", "funding_mark",
]
FACTOR_COLUMNS = ["distance_4h", "distance_15m", "width_4h", "width_15m"]
DAILY_COLUMNS = ["equity", "gross_exposure", "min_equity_in_bar"]
FILL_COLUMNS = [
    "bar", "basket", "action", "side", "layer", "price", "qty", "fee",
    "funding_cash", "close_pnl", "cash_equity", "basket_net", "avg_price",
]
METRICS = [
    "return", "max_dd", "intrabar_dd", "sharpe", "rounds", "wins", "long_rounds",
    "short_rounds", "long_net", "short_net", "stops", "max_layer", "max_layer_rounds",
    "turnover", "fees", "slippage", "funding", "max_exposure", "time_in_market",
    "worst_basket_pct", "max_hold_hours", "net_pnl", "profit_factor",
]
FIRST, ADD, TARGET, TIME, STOP, GAP_STOP, END, FUNDING = range(1, 9)
ACTION_NAMES = {
    FIRST: "entry", ADD: "add", TARGET: "target", TIME: "time", STOP: "stop",
    GAP_STOP: "gap_stop", END: "end", FUNDING: "funding",
}


def features(frame, lag_15m=False):
    """Index both sets of bands by their availability time and align to signal close."""
    close = pd.Series(
        frame.close.to_numpy(),
        index=pd.DatetimeIndex(pd.to_datetime(frame.timestamp_ms + BAR_MS, unit="ms", utc=True)),
    )

    def bands(series):
        window = series.rolling(20, min_periods=20)
        return pd.DataFrame({"mid": window.mean(), "half": 2 * window.std(ddof=0)})

    bands4 = bands(close.resample("4h", closed="right", label="right").last()).reindex(
        close.index, method="ffill"
    )
    bands15 = bands(close.shift(int(lag_15m)))
    out = pd.DataFrame(index=close.index)
    for label, band in (("4h", bands4), ("15m", bands15)):
        half = band.half.where(band.half > 0)
        out[f"distance_{label}"] = (close - band.mid) / half
        out[f"width_{label}"] = half / close
        out[f"mid_{label}"] = band.mid
        out[f"half_{label}"] = band.half
    return out


@njit(cache=True, inline="always")
def fill(log, count, bar, basket, action, side, layer, price, qty, fee, funding,
         close_pnl, cash, basket_net, avg):
    if log.shape[0] > 0:
        log[count, 0] = bar
        log[count, 1] = basket
        log[count, 2] = action
        log[count, 3] = side
        log[count, 4] = layer
        log[count, 5] = price
        log[count, 6] = qty
        log[count, 7] = fee
        log[count, 8] = funding
        log[count, 9] = close_pnl
        log[count, 10] = cash
        log[count, 11] = basket_net
        log[count, 12] = avg


@njit(cache=True)
def replay(market, factors, params, cfg, first_bar, end_bar, detailed=False):
    k4, k15, min4, max4, min15, max15 = params
    fee_rate, slip, initial, multiplier, max_layers, spacing, target, stop_risk, hours = cfg
    count = end_bar - first_bar
    trace = np.empty((count if detailed else 0, 3))
    logs = np.empty((count * 3 if detailed else 0, 13))
    log_count = 0

    cash = previous_day = STARTING_EQUITY
    peak = STARTING_EQUITY
    max_dd = intrabar_dd = 0.0
    daily_sum = daily_sq = 0.0
    days = 0
    first_i = side = pending = layer = rounds = wins = longs = shorts = stops = 0
    max_layer = full_layers = exposed = 0
    turnover = fees = slippage = funding = max_exposure = long_net = short_net = 0.0
    worst_basket = max_hold = gross_wins = gross_losses = 0.0
    qty = avg = basket_equity = step = last_fill = signal_width = 0.0

    for i in range(first_bar, end_bar):
        op, high, low, close, mark_op, mark_high, mark_low, mark_close, rate, fund_mark = market[i]
        if side != 0 and rate != 0.0:
            credit = -side * qty * fund_mark * rate
            cash += credit
            funding += credit
            fill(logs, log_count, i, rounds + 1, FUNDING, side, layer, fund_mark, qty,
                 0.0, credit, 0.0, cash, np.nan, avg)
            log_count += 1

        action = 0
        exit_reference = 0.0
        if side != 0:
            stop = (basket_equity * (1.0 - stop_risk) - cash + side * qty * avg) / (
                qty * (side - fee_rate) * (1.0 - side * slip)
            )
            if side * (op - stop) <= 0.0:
                action, exit_reference = GAP_STOP, op
            elif pending == TARGET or pending == TIME:
                action, exit_reference = pending, op

        if action == 0 and (abs(pending) == 1 or pending == ADD):
            if pending != ADD:
                side = pending
                basket_equity = cash
                layer = 0
                step = max(0.006, spacing * signal_width)
                first_i = i
            price = op * (1.0 + side * slip)
            notional = basket_equity * initial * multiplier**layer
            new_qty = notional / price
            avg = (avg * qty + notional) / (qty + new_qty)
            qty += new_qty
            fee = fee_rate * notional
            cash -= fee
            fees += fee
            slippage += new_qty * abs(price - op)
            turnover += notional
            last_fill = price
            layer += 1
            max_layer = max(max_layer, layer)
            fill(logs, log_count, i, rounds + 1, FIRST if layer == 1 else ADD, side, layer,
                 price, new_qty, fee, 0.0, 0.0, cash, np.nan, avg)
            log_count += 1
        pending = 0

        adverse_equity = cash
        exposure = 0.0
        if side != 0:
            exposed += 1
            equity_at_open = cash + side * qty * (mark_op - avg)
            exposure = qty * mark_op / equity_at_open
            if action == 0:
                trade_adverse = low if side == 1 else high
                mark_adverse = mark_low if side == 1 else mark_high
                stop = (basket_equity * (1.0 - stop_risk) - cash + side * qty * avg) / (
                    qty * (side - fee_rate) * (1.0 - side * slip)
                )
                if side * (op - stop) <= 0:
                    action, exit_reference = GAP_STOP, op
                elif side * (trade_adverse - stop) <= 0.0:
                    action, exit_reference = STOP, stop
                else:
                    adverse_equity = cash + side * qty * (mark_adverse - avg)
                    if i == end_bar - 1:
                        action, exit_reference = END, close

        if action != 0:
            price = exit_reference * (1.0 - side * slip)
            pnl = side * qty * (price - avg)
            fee = fee_rate * qty * price
            cash += pnl - fee
            fees += fee
            slippage += qty * abs(price - exit_reference)
            turnover += qty * price
            net = cash - basket_equity
            rounds += 1
            wins += net > 0.0
            stops += action == STOP or action == GAP_STOP
            full_layers += layer == max_layers
            if side == 1:
                longs += 1
                long_net += net
            else:
                shorts += 1
                short_net += net
            gross_wins += max(net, 0.0)
            gross_losses += max(-net, 0.0)
            worst_basket = min(worst_basket, net / basket_equity)
            hold = (i - first_i + (action == STOP or action == END)) / 4.0
            max_hold = max(max_hold, hold)
            adverse_equity = min(adverse_equity, cash)
            if action != END:
                adverse_equity = cash
            fill(logs, log_count, i, rounds, action, side, layer, price, qty, fee, 0.0,
                 pnl, cash, net, avg)
            log_count += 1
            side = 0
            qty = avg = 0.0

        equity = cash + side * qty * (mark_close - avg)
        intrabar_dd = max(intrabar_dd, 1.0 - min(adverse_equity, equity) / peak)
        peak = max(peak, equity)
        max_dd = max(max_dd, 1.0 - equity / peak)
        if side != 0:
            exposure = max(exposure, qty * mark_close / equity)
        max_exposure = max(max_exposure, exposure)
        if detailed:
            trace[i - first_bar, 0] = equity
            trace[i - first_bar, 1] = exposure
            trace[i - first_bar, 2] = min(adverse_equity, equity)
        if (i + 1) % BARS_PER_DAY == 0:
            change = np.log(equity / previous_day)
            daily_sum += change
            daily_sq += change * change
            days += 1
            previous_day = equity

        if i + 1 == end_bar:
            continue
        if side != 0:
            if side * (close / avg - 1.0) >= target:
                pending = TARGET
            elif i - first_i + 1 >= hours * 4.0:
                pending = TIME
            elif layer < max_layers and side * (close / last_fill - 1.0) <= -step:
                pending = ADD
        elif action == 0:
            d4, d15, w4, w15 = factors[i]
            if min4 <= w4 <= max4 and min15 <= w15 <= max15:
                if (k4 == 0.0 or d4 <= -k4) and (k15 == 0.0 or d15 <= -k15):
                    pending = 1
                elif (k4 == 0.0 or d4 >= k4) and (k15 == 0.0 or d15 >= k15):
                    pending = -1
                signal_width = w4

    variance = daily_sq / days - (daily_sum / days)**2
    sharpe = np.sqrt(365.25) * daily_sum / days / np.sqrt(variance) if variance > 0 else 0.0
    metrics = np.array((
        cash / STARTING_EQUITY - 1.0, max_dd, intrabar_dd, sharpe, float(rounds),
        float(wins), float(longs), float(shorts), long_net, short_net, float(stops),
        float(max_layer), float(full_layers), turnover, fees, slippage,
        funding, max_exposure, exposed / count, worst_basket, max_hold, cash - STARTING_EQUITY,
        gross_wins / gross_losses if gross_losses > 0 else np.nan,
    ))
    return metrics, trace, logs[:log_count]


@njit(parallel=True, cache=True)
def sweep(market, factors, params, cfg, first_bar, end_bar, metric_count):
    out = np.empty((params.shape[0], metric_count))
    for i in prange(params.shape[0]):
        metrics, _, _ = replay(market, factors, params[i], cfg, first_bar, end_bar)
        out[i] = metrics
    return out
