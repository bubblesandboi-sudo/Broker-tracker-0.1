# Grain Broker Tracker (Android)

A native Android starter application for recording grain brokerage orders, customer receipts, payments to mills, and delivery progress.

## Features
- Offline-first local Room database (data stays on this device).
- Order register with date, customer, grain, mill/brand, bag count, bag weight and rate per quintal.
- Automatic total weight and order value calculations.
- Separate dated payment entries for customer receipts and payments to mills.
- Derived customer payment status (Unpaid / Partial / Paid), outstanding balance, and mill-payment totals.
- Delivery status: Pending / Dispatched / Delivered.
- Last-updated date on orders and payment entries.
- Search orders by customer, grain or mill.

## Build
1. Install Android Studio (current stable) and Android SDK Platform 35.
2. Open this folder in Android Studio.
3. Allow Gradle sync and install any requested SDK/build components.
4. Run the `app` configuration on an Android device or emulator (Android 8.0 / API 26 or newer).

## Important limitations in this starter
- This is a first usable local prototype, not a production accounting package.
- No cloud sync, multi-user access, GST invoice generation, export/backup screen, or customer master screen yet.
- Order amount is calculated as (bags × bag kg ÷ 100) × rate per quintal. Confirm this matches your brokerage workflow before relying on totals.
- Payment entries are intentionally append-only in this version; corrections should be made by adding a clearly described adjustment rather than silently overwriting history.
- Database is stored locally. Back up the device before uninstalling the app or clearing app data.

## Suggested next development pass
Add CSV/Excel export, database backup/restore, customer and mill ledgers across all orders, edit/delete controls with audit history, and optional cloud sync.
