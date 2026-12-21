import os
import time
from datetime import datetime
import requests

WATCHLIST = [
    ("BTC", "BTC-USD", "USD"),
    ("VANG", "GC=F", "USD"),
    ("EURUSD", "EURUSD=X", "USD"),
    ("SPY", "SPY", "USD"),
]

POLL_SECONDS = 5
STOP_FILE = "STOP_BOT"
BLOCKS = "▁▂▃▄▅▆▇█"
CACHE = {}


def closes_1d(symbol: str) -> list[float]:
    url = f"https://query1.finance.yahoo.com/v8/finance/chart/{symbol}?range=3mo&interval=1d"
    try:
        r = requests.get(url, headers={"User-Agent": "Mozilla/5.0"}, timeout=10)
        if r.status_code != 200:
            return []
        res = (r.json().get("chart") or {}).get("result") or []
        if not res:
            return []
        raw = ((res[0].get("indicators") or {}).get("quote") or [{}])[0].get("close") or []
        return [float(x) for x in raw if x is not None]
    except Exception:
        return []


def rsi14(vals: list[float]) -> float:
    gains = [max(vals[i] - vals[i - 1], 0.0) for i in range(-14, 0)]
    losses = [max(vals[i - 1] - vals[i], 0.0) for i in range(-14, 0)]
    avg_l = sum(losses) / 14
    if avg_l == 0:
        return 100.0
    return 100.0 - 100.0 / (1.0 + (sum(gains) / 14) / avg_l)


def sparkline(vals: list[float], n: int = 12) -> str:
    data = vals[-n:]
    lo, hi = min(data), max(data)
    if hi - lo < 1e-9:
        return BLOCKS[4] * len(data)
    return "".join(BLOCKS[int((v - lo) / (hi - lo) * (len(BLOCKS) - 1))] for v in data)


def fmt_px(px: float, sym: str, ccy: str) -> str:
    if sym == "EURUSD=X":
        return f"{px:.4f}"
    return f"{px:,.0f}đ" if ccy == "VND" else f"${px:,.2f}"


def build_line(name: str, sym: str, ccy: str) -> str:
    c = closes_1d(sym)
    if len(c) >= 22:
        px = c[-1]
        ma20 = sum(c[-20:]) / 20
        r = rsi14(c)
        chart = sparkline(c, 12)
        if px > ma20 and 45 <= r <= 68:
            verdict, reason = "▲ NÊN MUA", "trên MA20, RSI đẹp"
        elif r > 68:
            verdict, reason = "✕ KHÔNG NÊN MUA", "RSI quá mua"
        elif px < ma20:
            verdict, reason = "✕ KHÔNG NÊN MUA", "dưới MA20"
        else:
            verdict, reason = "✕ KHÔNG NÊN MUA", "chưa đủ đà"
        line = f"{name:<6} {fmt_px(px, sym, ccy):>10} [{chart}] {verdict} ({reason})"
        CACHE[sym] = line
        return line
    if sym in CACHE:
        return CACHE[sym] + " [cũ]"
    return f"{name:<6} | ✕ KHÔNG NÊN MUA (mất dữ liệu)"


def render():
    now = datetime.now().strftime("%H:%M:%S")
    lines = [
        f"=== ORGAN ({now}) | 5s | FXPRO REF ===",
        *[build_line(name, sym, ccy) for name, sym, ccy in WATCHLIST],
        "Lưu ý: Chỉ tham chiếu; check spread/swap FxPro | Dừng: Ctrl+C / STOP_BOT",
    ]
    out = "\033[H\033[J" + "\n".join(lines) + "\n"
    print(out, end="", flush=True)


def main():
    while True:
        t0 = time.monotonic()
        if os.path.exists(STOP_FILE):
            print("\n[STOP] Đã dừng.")
            break
        render()
        end_at = t0 + POLL_SECONDS
        while time.monotonic() < end_at:
            if os.path.exists(STOP_FILE):
                print("\n[STOP] Đã dừng.")
                return
            time.sleep(0.25)


if __name__ == "__main__":
    main()
