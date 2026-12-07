# Architecture decision records

Each record captures one significant design decision: the context, the decision, its consequences, and the options considered. Records are numbered in order and never rewritten; a later record supersedes an earlier one if a decision changes.

| ADR | Decision | Status |
| --- | --- | --- |
| [0001](0001-mobile-framework-react-native-expo.md) | React Native with Expo for the iOS and Android app | Accepted |
| [0002](0002-backend-fastapi.md) | FastAPI (Python) for the backend API and jobs | Accepted |
| [0003](0003-hosting-cloud-run-neon.md) | Google Cloud Run and Neon Postgres for hosting | Accepted |
| [0004](0004-server-side-price-checks.md) | Run automatic price checks on the server | Superseded by 0007 |
| [0005](0005-parse-costco-documents-on-device.md) | Parse Costco account pages and receipt PDFs on the phone | Accepted; PDF part superseded by 0006 |
| [0006](0006-receipt-screenshots-on-device-ocr.md) | Import receipt screenshots with on-device text recognition | Accepted |
| [0007](0007-price-checks-on-the-phone.md) | Run price checks on the phone, in an in-app browser view | Accepted |
| [0008](0008-read-warehouse-savings-with-accessibility.md) | Read Warehouse Savings from the Costco app with an accessibility service | Accepted |
| [0009](0009-price-drop-alerts-as-local-notifications.md) | Price-drop alerts as local notifications on the phone | Accepted |
| [0010](0010-read-receipts-from-the-costco-app.md) | Read warehouse receipts from the Costco app | Accepted |
| [0011](0011-record-online-orders.md) | Record online orders from the Costco app | Accepted |
