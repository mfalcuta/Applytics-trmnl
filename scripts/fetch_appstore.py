#!/usr/bin/env python3
"""
Fetch App Store Connect download + revenue stats and push them to a TRMNL
private-plugin webhook.

Pipeline
--------
1. Sign a short-lived ES256 JWT with your App Store Connect API key (.p8).
2. Download the last N daily Sales reports (gzipped TSV) from
   GET /v1/salesReports and parse them.
3. Aggregate downloads + developer proceeds for: latest day, trailing 7 days,
   trailing 30 days, and per-app over 30 days.
4. Fetch the current star rating + rating count per app from the public
   iTunes Lookup API (no auth needed).
5. POST a compact `merge_variables` payload to the TRMNL webhook.

Everything is configured through environment variables (see .env.example).
Run with DRY_RUN=1 to print the payload instead of posting it.

Apple report nuance: daily reports lag ~1-2 days and a day with zero sales
returns HTTP 404 (no report). We treat 404 as "no data for that day" and use
the most recent day that *did* return a report as the headline ("today").
"""

from __future__ import annotations

import gzip
import io
import csv
import json
import os
import sys
import time
from collections import defaultdict
from datetime import datetime, timedelta, timezone

import jwt  # PyJWT
import requests

ASC_BASE = "https://api.appstoreconnect.apple.com"
ITUNES_LOOKUP = "https://itunes.apple.com/lookup"


# --------------------------------------------------------------------------- #
# Configuration
# --------------------------------------------------------------------------- #
def env(name: str, default: str | None = None, required: bool = False) -> str | None:
    val = os.environ.get(name, default)
    if required and not val:
        sys.exit(f"ERROR: missing required environment variable {name}")
    return val


KEY_ID = env("ASC_KEY_ID")
ISSUER_ID = env("ASC_ISSUER_ID")
VENDOR_NUMBER = env("ASC_VENDOR_NUMBER")
WEBHOOK_URL = env("TRMNL_WEBHOOK_URL")

# Storefront used for star ratings via the iTunes lookup API.
STOREFRONT = env("ASC_STOREFRONT", "us")
# How many days back to pull. 35 safely covers a 30-day window plus the
# 1-2 day report-availability lag at the recent end.
# 65 days covers the last 30 days plus the 30 before them (for the ▲/▼ change)
# and the 1-2 day report lag.
DAYS_BACK = int(env("DAYS_BACK", "65"))
# Max apps to include in the per-app list (keeps payload under TRMNL's 2 KB).
TOP_APPS = int(env("TOP_APPS", "6"))
# Optional pinned report version, e.g. "1_1". Leave unset to let Apple default.
REPORT_VERSION = env("ASC_REPORT_VERSION")
DRY_RUN = bool(env("DRY_RUN"))
# Optional: scope to one or more apps by numeric Apple ID (comma-separated).
# Unset = whole account.  e.g.  ASC_APP_ID=1234567890  or  1234567890,9876543210
APP_FILTER = {x.strip() for x in (env("ASC_APP_ID", "") or "").split(",") if x.strip()}
print(f"App filter enabled: {bool(APP_FILTER)} | IDs: {APP_FILTER}")

def load_private_key() -> str:
    """Return the PEM private key from ASC_PRIVATE_KEY or ASC_PRIVATE_KEY_PATH."""
    inline = os.environ.get("ASC_PRIVATE_KEY")
    if inline:
        # GitHub Secrets keep real newlines; locally a single-line var may use \n.
        return inline.replace("\\n", "\n")
    path = os.environ.get("ASC_PRIVATE_KEY_PATH")
    if path and os.path.exists(path):
        with open(path, "r") as fh:
            return fh.read()
    sys.exit(
        "ERROR: provide the App Store Connect key via ASC_PRIVATE_KEY "
        "(PEM contents) or ASC_PRIVATE_KEY_PATH (path to the .p8 file)."
    )


# --------------------------------------------------------------------------- #
# Auth
# --------------------------------------------------------------------------- #
def generate_token(private_key: str) -> str:
    """Create a short-lived (≤20 min) ES256 JWT for the App Store Connect API."""
    now = int(time.time())
    payload = {
        "iss": ISSUER_ID,
        "iat": now,
        "exp": now + 19 * 60,  # 19 min, comfortably under Apple's 20 min cap
        "aud": "appstoreconnect-v1",
    }
    headers = {"alg": "ES256", "kid": KEY_ID, "typ": "JWT"}
    return jwt.encode(payload, private_key, algorithm="ES256", headers=headers)


# --------------------------------------------------------------------------- #
# Sales reports
# --------------------------------------------------------------------------- #
def is_app_download(product_type: str) -> bool:
    """
    Heuristic for what counts as a "download".

    Sales-report rows carry a Product Type Identifier. We exclude:
      - in-app purchases / subscriptions  -> codes starting with "IA"
      - app updates                       -> codes starting with "7"
      - redownloads                       -> codes starting with "3"
    Everything else (free + paid first downloads, universal, bundles) is
    counted, matching "Units" in App Store Connect. Tune this to match how you think about downloads.
    """
    pt = (product_type or "").strip().upper()
    if pt.startswith("IA"):
        return False
    if pt.startswith("7"):
        return False
    if pt.startswith("3"):
        return False
    return True


def parse_report(raw_gzip: bytes) -> list[dict]:
    """Gunzip a Sales report and return its rows as dicts keyed by column name."""
    text = gzip.decompress(raw_gzip).decode("utf-8", errors="replace")
    reader = csv.DictReader(io.StringIO(text), delimiter="\t")
    return [row for row in reader]


def fetch_daily_report(token: str, report_date: str) -> list[dict] | None:
    """
    GET one daily SALES/SUMMARY report. Returns parsed rows, or None when the
    report does not exist (404 = no sales that day, or not generated yet).
    Raises on auth / parameter errors so they surface loudly.
    """
    params = {
        "filter[frequency]": "DAILY",
        "filter[reportType]": "SALES",
        "filter[reportSubType]": "SUMMARY",
        "filter[vendorNumber]": VENDOR_NUMBER,
        "filter[reportDate]": report_date,
    }
    if REPORT_VERSION:
        params["filter[version]"] = REPORT_VERSION

    resp = requests.get(
        f"{ASC_BASE}/v1/salesReports",
        params=params,
        headers={"Authorization": f"Bearer {token}", "Accept": "application/a-gzip"},
        timeout=60,
    )

    if resp.status_code == 200:
        return parse_report(resp.content)
    if resp.status_code == 404:
        return None  # no report for this day
    if resp.status_code in (401, 403):
        sys.exit(
            f"ERROR: App Store Connect returned {resp.status_code}. Check that the "
            "API key is valid and has SALES (or Admin/Finance) access, and that the "
            f"Issuer ID / Key ID / Vendor Number are correct.\n{resp.text[:400]}"
        )
    sys.exit(f"ERROR: salesReports {report_date} -> {resp.status_code}\n{resp.text[:400]}")


def to_float(value: str) -> float:
    try:
        return float((value or "0").strip())
    except ValueError:
        return 0.0


def to_int(value: str) -> int:
    try:
        return int(float((value or "0").strip()))
    except ValueError:
        return 0


# Optional: only count these in-app purchases (product IDs, comma-separated).
# Empty (recommended) = every in-app purchase of the app(s), found automatically.
IAP_PRODUCTS = {x.strip() for x in (env("ASC_IAP_PRODUCTS", "") or "").split(",") if x.strip()}
# Proceeds arrive in each storefront's currency (EUR, USD, GBP, ...). They're
# converted to this one currency with the European Central Bank's daily rates.
PROCEEDS_CURRENCY = (env("PROCEEDS_CURRENCY", "USD") or "USD").strip().upper()
RATES_URL = "https://api.frankfurter.dev/v1/latest"


def fetch_rates() -> dict[str, float]:
    """1 EUR = rate units of each currency (ECB reference rates, no key needed)."""
    try:
        resp = requests.get(RATES_URL, params={"base": "EUR"}, timeout=20)
        resp.raise_for_status()
        rates = {k.upper(): float(v) for k, v in resp.json().get("rates", {}).items()}
        rates["EUR"] = 1.0
        return rates
    except (requests.RequestException, ValueError) as exc:
        print(f"WARNING: exchange rates unavailable ({exc}); proceeds in other "
              f"currencies than {PROCEEDS_CURRENCY} are left out.")
        return {PROCEEDS_CURRENCY: 1.0} if PROCEEDS_CURRENCY != "EUR" else {"EUR": 1.0}


def convert(amount: float, cur: str, rates: dict[str, float]) -> float | None:
    """Amount in `cur` -> PROCEEDS_CURRENCY, or None if a rate is missing."""
    if cur == PROCEEDS_CURRENCY:
        return amount
    if cur not in rates or PROCEEDS_CURRENCY not in rates:
        return None
    return amount / rates[cur] * rates[PROCEEDS_CURRENCY]


def is_iap(product_type: str) -> bool:
    return (product_type or "").strip().upper().startswith("IA")


def collect(token: str):
    """
    Pull DAYS_BACK daily reports and build:
      by_date[date] = {"downloads": int, "revenue": float, "purchases": int}
      apps[apple_id] = {"name", "downloads", "revenue"}  (30-day totals)
      currency: PROCEEDS_CURRENCY

    Proceeds are matched to apps automatically: an in-app purchase row names
    its app in "Parent Identifier" (the app's SKU), so each purchase counts
    for the app it belongs to. ASC_IAP_PRODUCTS can still narrow this down.
    """
    today = datetime.now(timezone.utc).date()
    reports: dict[int, tuple[str, list[dict]]] = {}
    # day 1 = yesterday (today's report never exists yet)
    for offset in range(1, DAYS_BACK + 1):
        date_str = (today - timedelta(days=offset)).isoformat()
        rows = fetch_daily_report(token, date_str)
        if rows is not None:
            reports[offset] = (date_str, rows)

    # App SKU -> app Apple ID, learned from the app's own rows.
    sku_to_app: dict[str, str] = {}
    for _, rows in reports.values():
        for row in rows:
            if is_iap(row.get("Product Type Identifier", "")):
                continue
            app_id = (row.get("Apple Identifier") or "").strip()
            sku = (row.get("SKU") or "").strip()
            if app_id and sku:
                sku_to_app[sku] = app_id

    def owner_app(row: dict) -> str:
        """Apple ID of the app a row belongs to (purchases -> their parent app)."""
        if is_iap(row.get("Product Type Identifier", "")):
            parent = (row.get("Parent Identifier") or "").strip()
            return sku_to_app.get(parent, f"sku:{parent}")
        return (row.get("Apple Identifier") or "").strip()

    by_date: dict[str, dict] = {}
    app_totals: dict[str, dict] = defaultdict(
        lambda: {"name": "", "downloads": 0, "revenue": 0.0}
    )
    products: dict[str, dict] = defaultdict(lambda: {"name": "", "sold": 0, "revenue": 0.0})
    rates = fetch_rates()
    missing_rates: dict[str, float] = defaultdict(float)

    for offset, (date_str, rows) in sorted(reports.items()):
        day_downloads = 0
        day_revenue = 0.0
        day_purchases = 0
        day_redownloads = 0
        within_30 = offset <= 30

        for row in rows:
            units = to_int(row.get("Units", "0"))
            # "Developer Proceeds" is per-unit; row total = units * proceeds.
            # Refunds come through as negative units, so they subtract.
            proceeds = to_float(row.get("Developer Proceeds", "0")) * units
            product_type = row.get("Product Type Identifier", "")
            cur = (row.get("Currency of Proceeds") or "USD").strip().upper() or "USD"
            apple_id = (row.get("Apple Identifier") or "").strip()
            sku = (row.get("SKU") or "").strip()
            title = (row.get("Title") or "").strip()
            app_id = owner_app(row)

            if APP_FILTER and app_id not in APP_FILTER:
                continue  # scoped to specific app(s) via ASC_APP_ID
            if IAP_PRODUCTS and is_iap(product_type) and sku not in IAP_PRODUCTS:
                continue  # optional: only the listed in-app purchases

            # --- Proceeds (paid app sales + in-app purchases) -------------
            if proceeds:
                value = convert(proceeds, cur, rates)
                if value is None:
                    missing_rates[cur] += proceeds
                else:
                    day_revenue += value
                    if within_30:
                        app_totals[app_id]["revenue"] += value
                        if is_iap(product_type):
                            products[sku]["revenue"] += value
            if is_iap(product_type):
                day_purchases += units
                if within_30:
                    products[sku]["sold"] += units
                    products[sku]["name"] = products[sku]["name"] or title or sku

            # --- Downloads ------------------------------------------------
            if not is_iap(product_type) and product_type.strip().startswith("3"):
                day_redownloads += units
            if not is_iap(product_type) and is_app_download(product_type):
                day_downloads += units
                if within_30 and apple_id:
                    a = app_totals[apple_id]
                    if title:
                        a["name"] = title
                    a["downloads"] += units

        by_date[date_str] = {"downloads": day_downloads, "revenue": day_revenue,
                             "redownloads": day_redownloads,
                             "purchases": day_purchases}

    if missing_rates:
        print("WARNING: no exchange rate for " + ", ".join(
            f"{v:.2f} {k}" for k, v in missing_rates.items()) + " (left out).")
    if products:
        print("In-app purchases (30 days):")
        for sku, p in sorted(products.items(), key=lambda kv: -kv[1]["revenue"]):
            print(f"  {sku}: {p['sold']} sold, {p['revenue']:.2f} {PROCEEDS_CURRENCY}")
    for app_id, a in app_totals.items():
        if app_id.startswith("sku:") and not a["name"]:
            a["name"] = app_id[4:]  # purchases of an app with no downloads this month
    return by_date, app_totals, PROCEEDS_CURRENCY


def window_totals(by_date: dict[str, dict], latest: str, days: int):
    """Sum downloads + revenue over `days` ending at (and including) `latest`."""
    end = datetime.fromisoformat(latest).date()
    downloads, revenue = 0, 0.0
    for i in range(days):
        d = (end - timedelta(days=i)).isoformat()
        if d in by_date:
            downloads += by_date[d]["downloads"]
            revenue += by_date[d]["revenue"]
    return downloads, revenue


def window_purchases(by_date: dict[str, dict], latest: str, days: int) -> int:
    end = datetime.fromisoformat(latest).date()
    return sum(by_date.get((end - timedelta(days=i)).isoformat(), {}).get("purchases", 0)
               for i in range(days))


# --------------------------------------------------------------------------- #
# Ratings (public iTunes Lookup API — no auth)
# --------------------------------------------------------------------------- #
def fetch_rating(apple_id: str) -> tuple[float | None, int]:
    try:
        resp = requests.get(
            ITUNES_LOOKUP,
            params={"id": apple_id, "country": STOREFRONT},
            timeout=20,
        )
        data = resp.json()
        if data.get("resultCount"):
            res = data["results"][0]
            avg = res.get("averageUserRating")
            count = res.get("userRatingCount", 0) or 0
            return (round(float(avg), 1) if avg is not None else None, int(count))
    except (requests.RequestException, ValueError, KeyError):
        pass
    return (None, 0)


# --------------------------------------------------------------------------- #
# App Store analytics: impressions, product page views, conversion rate
# --------------------------------------------------------------------------- #
# Uses Apple's Analytics Reports API. Apple has to be asked once, with an
# Admin key, to start generating these reports for your app (run the workflow
# manually with "Set up analytics" ticked). After that the normal Sales key
# can read them. If anything here fails, the screen still gets downloads.
ANALYTICS_REQUEST_ID = env("ASC_ANALYTICS_REQUEST_ID")
ADMIN_KEY_ID = env("ASC_ADMIN_KEY_ID")
SETUP_ANALYTICS = (env("SETUP_ANALYTICS", "") or "").lower() == "true"
ANALYTICS_DAYS = 30
ENGAGEMENT_REPORT = "App Store Discovery and Engagement Standard"
DOWNLOADS_REPORT = "App Store Downloads Standard"


def token_for(key_id: str, private_key: str) -> str:
    now = int(time.time())
    return jwt.encode(
        {"iss": ISSUER_ID, "iat": now, "exp": now + 19 * 60, "aud": "appstoreconnect-v1"},
        private_key, algorithm="ES256", headers={"alg": "ES256", "kid": key_id, "typ": "JWT"},
    )


def asc_get_all(token: str, url: str, params: dict | None = None) -> list[dict]:
    """GET a paginated App Store Connect list, following links.next."""
    items: list[dict] = []
    while url:
        resp = requests.get(url, params=params, timeout=60,
                            headers={"Authorization": f"Bearer {token}"})
        if not resp.ok:
            raise RuntimeError(f"GET {url} -> {resp.status_code}: {resp.text[:300]}")
        body = resp.json()
        items.extend(body.get("data", []))
        url = (body.get("links") or {}).get("next")
        params = None  # the next link already carries the query
    return items


def find_ongoing_request(token: str, app_id: str) -> str | None:
    reqs = asc_get_all(token, f"{ASC_BASE}/v1/apps/{app_id}/analyticsReportRequests",
                       {"filter[accessType]": "ONGOING"})
    for r in reqs:
        if not (r.get("attributes") or {}).get("stoppedDueToInactivity"):
            return r["id"]
    return None


def setup_analytics(app_id: str) -> str:
    """One-time: ask Apple to start generating analytics reports (Admin key)."""
    admin_pem = (os.environ.get("ASC_ADMIN_PRIVATE_KEY") or "").replace("\\n", "\n")
    if not (ADMIN_KEY_ID and admin_pem):
        sys.exit("ERROR: analytics setup needs the ASC_ADMIN_KEY_ID and "
                 "ASC_ADMIN_PRIVATE_KEY secrets (a temporary Admin key).")
    token = token_for(ADMIN_KEY_ID, admin_pem)
    request_id = find_ongoing_request(token, app_id)
    if not request_id:
        resp = requests.post(
            f"{ASC_BASE}/v1/analyticsReportRequests", timeout=60,
            headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"},
            json={"data": {
                "type": "analyticsReportRequests",
                "attributes": {"accessType": "ONGOING"},
                "relationships": {"app": {"data": {"type": "apps", "id": app_id}}},
            }},
        )
        if not resp.ok:
            sys.exit(f"ERROR: creating the analytics request failed -> "
                     f"{resp.status_code}\n{resp.text[:400]}")
        request_id = resp.json()["data"]["id"]
        print("Analytics report request created. Apple needs 1-2 days to "
              "generate the first reports.")
    print("\n" + "=" * 60)
    print("ANALYTICS SET UP. Add this as a repository secret:")
    print(f"  Name:  ASC_ANALYTICS_REQUEST_ID\n  Value: {request_id}")
    print("Then delete the ASC_ADMIN_* secrets and revoke the Admin key.")
    print("=" * 60 + "\n")
    return request_id


def read_report_rows(token: str, report_id: str, since: str) -> dict[str, list[dict]]:
    """
    Rows of a daily analytics report, grouped by their Date column.
    A newer instance replaces an older one for the same Date (Apple's rule),
    so we apply instances oldest -> newest and overwrite per date.
    """
    instances = asc_get_all(token, f"{ASC_BASE}/v1/analyticsReports/{report_id}/instances",
                            {"filter[granularity]": "DAILY", "limit": 200})
    instances = [i for i in instances
                 if (i.get("attributes") or {}).get("processingDate", "") >= since]
    instances.sort(key=lambda i: i["attributes"]["processingDate"])
    by_date: dict[str, list[dict]] = {}
    for inst in instances:
        rows: list[dict] = []
        segments = asc_get_all(token, f"{ASC_BASE}/v1/analyticsReportInstances/{inst['id']}/segments")
        for seg in segments:
            url = (seg.get("attributes") or {}).get("url")
            if not url:
                continue
            raw = requests.get(url, timeout=120)  # pre-signed URL, no auth header
            raw.raise_for_status()
            data = raw.content
            if data[:2] == b"\x1f\x8b":
                data = gzip.decompress(data)
            text = data.decode("utf-8", errors="replace")
            delim = "\t" if "\t" in text.split("\n", 1)[0] else ","
            rows.extend(csv.DictReader(io.StringIO(text), delimiter=delim))
        fresh: dict[str, list[dict]] = defaultdict(list)
        for row in rows:
            fresh[(row.get("Date") or "").strip()].append(row)
        by_date.update(fresh)  # newer processing date wins for each Date
    return by_date


def collect_analytics(app_id: str, request_id: str | None) -> dict:
    """Impressions, product page views and conversion rate over ~30 days."""
    token = generate_token(load_private_key())
    if not request_id:
        request_id = find_ongoing_request(token, app_id)
    if not request_id:
        print("Analytics: not set up yet (run the workflow with 'Set up analytics').")
        return {}
    reports = asc_get_all(token, f"{ASC_BASE}/v1/analyticsReportRequests/{request_id}/reports")
    by_name = {(r.get("attributes") or {}).get("name") or "": r["id"] for r in reports}

    def pick(wanted: str, must_contain: str) -> str | None:
        if wanted in by_name:
            return by_name[wanted]
        for name, rid in by_name.items():  # tolerate small naming differences
            if must_contain in name.lower() and name.lower().endswith("standard"):
                return rid
        return None

    engagement_id = pick(ENGAGEMENT_REPORT, "discovery and engagement")
    downloads_id = pick(DOWNLOADS_REPORT, "downloads")
    if not (engagement_id and downloads_id):
        print("Analytics: reports not generated yet (Apple takes 1-2 days). "
              f"Available: {sorted(by_name)[:10]}")
        return {}

    since = (datetime.now(timezone.utc).date() - timedelta(days=ANALYTICS_DAYS + 5)).isoformat()
    engagement = read_report_rows(token, engagement_id, since)
    downloads = read_report_rows(token, downloads_id, since)

    dates = sorted(d for d in set(engagement) & set(downloads) if d)
    if not dates:
        print("Analytics: no rows yet.")
        return {}
    last = datetime.fromisoformat(dates[-1]).date()
    window = {(last - timedelta(days=i)).isoformat() for i in range(ANALYTICS_DAYS)}

    impressions = unique_impressions = page_views = 0
    daily_impressions: dict[str, int] = {}
    for d in window:
        for row in engagement.get(d, []):
            if app_id and (row.get("App Apple Identifier") or "").strip() != app_id:
                continue
            event = (row.get("Event") or "").strip().lower()
            if event not in ("impression", "page view"):
                continue
            counts, uniques = to_int(row.get("Counts")), to_int(row.get("Unique Counts"))
            # App Store Connect's "Impressions" include product page views.
            impressions += counts
            daily_impressions[d] = daily_impressions.get(d, 0) + counts
            unique_impressions += uniques
            if event == "page view" and (row.get("Page Type") or "").strip().lower() == "product page":
                page_views += counts

    total_downloads = 0
    for d in window:
        for row in downloads.get(d, []):
            if app_id and (row.get("App Apple Identifier") or "").strip() != app_id:
                continue
            kind = (row.get("Download Type") or "").strip().lower()
            if kind == "first-time download":  # re-downloads are ignored everywhere
                total_downloads += to_int(row.get("Counts"))

    conversion = (total_downloads / unique_impressions * 100) if unique_impressions else 0.0
    print(f"Analytics {min(window)}..{max(window)}: impressions={impressions} "
          f"unique={unique_impressions} page_views={page_views} "
          f"downloads={total_downloads} conversion={conversion:.1f}%")
    return {
        "impressions_30d": impressions,
        "page_views_30d": page_views,
        "conversion_30d": f"{conversion:.1f}%",
        "analytics_until": last.strftime("%b %-d"),
        "_impressions_daily": daily_impressions,  # for the chart; not sent as-is
    }


# --------------------------------------------------------------------------- #
# Payload + push
# --------------------------------------------------------------------------- #
def money(value: float) -> str:
    return f"{value:,.2f}"


# --------------------------------------------------------------------------- #
# Daily downloads chart
# --------------------------------------------------------------------------- #
# Days shown in the chart (7 or 30 work well).
CHART_DAYS = int(env("CHART_DAYS", "15"))
# Chart drawing area is 300 x 100 SVG units; the template stretches it.
CHART_W, CHART_H = 300, 100


def nice_max(value: int) -> int:
    """Round the chart's top up to a tidy number (5, 10, 15, 20, 25, 50, ...)."""
    for top in (5, 10, 15, 20, 25, 30, 40, 50, 75, 100, 150, 200, 250, 500,
                1000, 1500, 2000, 2500, 5000, 10000):
        if value <= top:
            return top
    step = 10 ** (len(str(value)) - 1)
    return -(-value // step) * step


def build_chart(by_date: dict[str, dict], latest: str, days: int,
                impressions: dict[str, int] | None = None) -> dict:
    """
    Stacked daily bars as SVG path data in a 600 x 100 box: first-time
    downloads at the bottom (chart_new), re-downloads on top (chart_re).
    Impressions are a line on their own scale (right axis), drawn for the
    days that have analytics data.
    """
    end = datetime.fromisoformat(latest).date()
    dates = [end - timedelta(days=i) for i in range(days - 1, -1, -1)]
    new = [by_date.get(d.isoformat(), {}).get("downloads", 0) for d in dates]
    re_ = [by_date.get(d.isoformat(), {}).get("redownloads", 0) for d in dates]
    sold = [max(by_date.get(d.isoformat(), {}).get("purchases", 0), 0) for d in dates]
    top = nice_max(max([a + b for a, b in zip(new, re_)] + sold + [0]))
    w, h = 600, 100
    slot = w / days
    # Two bars per day: downloads (stacked) on the left, purchases on the right.
    bar = round(slot * 0.38, 1)
    gap = round(slot * 0.06, 1)
    left = round((slot - 2 * bar - gap) / 2, 1)
    path_new, path_re, path_sold = [], [], []
    for i, (n, r, p) in enumerate(zip(new, re_, sold)):
        x = round(i * slot + left, 1)
        y_new = round(h - n / top * h, 1)
        y_top = round(h - (n + r) / top * h, 1)
        if n > 0:
            path_new.append(f"M{x} {h}V{y_new}h{bar}V{h}Z")
        if r > 0:
            path_re.append(f"M{x} {y_new}V{y_top}h{bar}V{y_new}Z")
        if p > 0:
            xs = round(x + bar + gap, 1)
            path_sold.append(f"M{xs} {h}V{round(h - p / top * h, 1)}h{bar}V{h}Z")
    best = max(range(days), key=lambda i: new[i]) if any(new) else None

    # Impressions line (right axis), centred on each day's bar.
    imp_points, imp_top = "", 0
    imp = impressions or {}
    imp_values = [(i, imp.get(d.isoformat())) for i, d in enumerate(dates)]
    imp_values = [(i, v) for i, v in imp_values if v is not None]
    if imp_values:
        imp_top = nice_max(max(v for _, v in imp_values))
        imp_points = " ".join(
            f"{round(i * slot + slot / 2, 1)},{round(h - v / imp_top * h, 1)}" for i, v in imp_values)
    return {
        "chart_imp": imp_points,
        "chart_imp_max": f"{imp_top:,}",
        "chart_imp_half": f"{imp_top // 2:,}",
        "chart_new": "".join(path_new),
        "chart_re": "".join(path_re),
        "chart_sold": "".join(path_sold),
        "chart_max": top,
        "chart_half": top // 2 if top % 2 == 0 else round(top / 2, 1),
        "chart_start": dates[0].strftime("%b %-d"),
        "chart_mid": dates[len(dates) // 2].strftime("%b %-d"),
        "chart_end": dates[-1].strftime("%b %-d"),
        "chart_days": days,
        "chart_best": f"Best day: {dates[best].strftime('%b %-d')} · {new[best]}" if best is not None else "",
    }


def change(now: float, before: float) -> str:
    """'▲ 12%' / '▼ 5%' compared with the previous period ('' when unknown)."""
    if before <= 0:
        return ""
    pct = (now - before) / before * 100
    if abs(pct) < 0.5:
        return "= 0%"
    return f"{'▲' if pct > 0 else '▼'} {abs(pct):.0f}%"


def window_field(by_date: dict[str, dict], end_date: str, days: int, field: str) -> float:
    end = datetime.fromisoformat(end_date).date()
    return sum(by_date.get((end - timedelta(days=i)).isoformat(), {}).get(field, 0)
               for i in range(days))


def build_payload(by_date, app_totals, currency, analytics=None) -> dict:
    if not by_date:
        # Brand-new app or no sales yet: push zeros so the screen still renders.
        return {
            "merge_variables": {
                "has_data": False,
                "updated_at": "No data yet",
                "downloads_day": 0,
                "downloads_7d": 0,
                "downloads_30d": 0,
                "revenue_day": "0.00",
                "revenue_7d": "0.00",
                "revenue_30d": "0.00",
                "currency": currency,
                "apps": [],
            }
        }

    latest = max(by_date.keys())
    dl_day, rev_day = window_totals(by_date, latest, 1)
    dl_7, rev_7 = window_totals(by_date, latest, 7)
    dl_30, rev_30 = window_totals(by_date, latest, 30)

    # Top apps by 30-day downloads (fall back to revenue for paid apps).
    ranked = sorted(
        app_totals.items(),
        key=lambda kv: (kv[1]["downloads"], kv[1]["revenue"]),
        reverse=True,
    )[:TOP_APPS]

    apps = []
    for apple_id, a in ranked:
        rating, rating_count = fetch_rating(apple_id)
        apps.append(
            {
                "name": a["name"] or apple_id,
                "downloads_30d": a["downloads"],
                "revenue_30d": money(a["revenue"]),
                "rating": f"{rating:.1f}" if rating is not None else "—",
                "ratings_count": rating_count,
            }
        )

    analytics = dict(analytics or {})
    impressions_daily = analytics.pop("_impressions_daily", {})
    chart = build_chart(by_date, latest, CHART_DAYS, impressions_daily)

    # Change vs the previous period of the same length.
    def prev_end(days: int) -> str:
        return (datetime.fromisoformat(latest).date() - timedelta(days=days)).isoformat()
    changes = {
        f"change_{label}": change(window_field(by_date, latest, n, "downloads"),
                                  window_field(by_date, prev_end(n), n, "downloads"))
        for label, n in (("day", 1), ("7d", 7), ("30d", 30))
    }

    pretty_date = datetime.fromisoformat(latest).strftime("%b %-d, %Y")
    return {
        "merge_variables": {
            "has_data": True,
            "updated_at": pretty_date,
            "downloads_day": dl_day,
            "downloads_7d": dl_7,
            "downloads_30d": dl_30,
            "revenue_day": money(rev_day),
            "revenue_7d": money(rev_7),
            "revenue_30d": money(rev_30),
            "currency": currency,
            "purchases_day": window_purchases(by_date, latest, 1),
            "purchases_7d": window_purchases(by_date, latest, 7),
            "purchases_30d": window_purchases(by_date, latest, 30),
            "redownloads_day": int(window_field(by_date, latest, 1, "redownloads")),
            "redownloads_7d": int(window_field(by_date, latest, 7, "redownloads")),
            "redownloads_30d": int(window_field(by_date, latest, 30, "redownloads")),
            "apps": apps,
            **changes,
            **chart,
            **(analytics or {}),
        }
    }


def trim_to_size(payload: dict, limit: int = 4800) -> dict:
    """Drop trailing apps until the JSON fits TRMNL's 5 kB webhook limit."""
    apps = payload["merge_variables"]["apps"]
    while apps and len(json.dumps(payload)) > limit:
        apps.pop()
    return payload


def push(payload: dict) -> None:
    size = len(json.dumps(payload))
    print(f"Payload ({size} bytes):")
    print(json.dumps(payload, indent=2, ensure_ascii=False))

    if DRY_RUN:
        print("\nDRY_RUN set — not posting to TRMNL.")
        return

    resp = requests.post(WEBHOOK_URL, json=payload, timeout=30)
    if resp.status_code == 429:
        sys.exit("ERROR: TRMNL rate limit (429). Free tier allows 12 pushes/hour.")
    if not resp.ok:
        sys.exit(f"ERROR: TRMNL webhook -> {resp.status_code}\n{resp.text[:400]}")
    print(f"\nPushed to TRMNL OK ({resp.status_code}).")


def main() -> None:
    _req = {"ASC_KEY_ID": KEY_ID, "ASC_ISSUER_ID": ISSUER_ID,
            "ASC_VENDOR_NUMBER": VENDOR_NUMBER, "TRMNL_WEBHOOK_URL": WEBHOOK_URL}
    _missing = [k for k, v in _req.items() if not v]
    if len(_missing) == len(_req):
        print("No App Store Connect credentials configured \u2014 skipping. "
              "Fork this repo and add the secrets (see README) to activate. "
              "(Expected on the upstream template repo.)")
        return
    if _missing:
        sys.exit("ERROR: missing required secret(s): " + ", ".join(_missing))
    private_key = load_private_key()
    token = generate_token(private_key)
    by_date, app_totals, currency = collect(token)

    analytics = {}
    app_id = sorted(APP_FILTER)[0] if APP_FILTER else ""
    request_id = ANALYTICS_REQUEST_ID
    if SETUP_ANALYTICS:
        if not app_id:
            sys.exit("ERROR: analytics needs the ASC_APP_ID secret (your app's Apple ID).")
        request_id = setup_analytics(app_id)
    if app_id:
        try:
            analytics = collect_analytics(app_id, request_id)
        except Exception as exc:  # never let analytics break the download stats
            print(f"Analytics skipped: {exc}")

    payload = trim_to_size(build_payload(by_date, app_totals, currency, analytics))
    push(payload)


if __name__ == "__main__":
    main()
