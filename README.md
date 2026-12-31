# T's Broker Tracker (Android)

A native Android application for grain brokerage order management, customer receipts, mill payments, delivery tracking, and mill-wise truck planning.

## Features
- Offline-first Room database.
- Order register with customer and grain autofill.
- Separate mill and brand fields. Brand suggestions are filtered by the selected mill.
- Automatic weight and order value calculations.
- Customer receipts and mill payments with transaction history.
- Delivery status: Pending / Dispatched / Delivered.
- Business overview with separate Pending and Dispatched order count cards.
- Mill register showing mill-wise orders and pending tonnage.
- Truck planning tab totals only Pending orders for each mill. Dispatched and Delivered orders are excluded.
- Persistent light/dark mode preference.
- Search orders by customer, grain or mill.
- Shareable business report.

## Build
1. Install Android Studio and Android SDK Platform 35.
2. Open this folder in Android Studio.
3. Allow Gradle sync.
4. Run the app on an Android device or emulator (Android 8.0 / API 26 or newer).

## Data and migration
The app stores data locally on the device. Database migrations preserve existing orders and payment history. Existing legacy mill/brand values are migrated into the mill field; new entries store mill and brand separately.

## Important
This is a local prototype, not a production accounting package. It does not yet include cloud sync, multi-user access, GST invoices, or export/restore tools. Back up the device before uninstalling the app or clearing its data.
