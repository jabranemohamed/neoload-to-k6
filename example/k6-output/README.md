# K6 Scripts — E-Commerce Demo

Generated from NeoLoad project by **neoload-to-k6** plugin.

## Prerequisites

- [K6 v2.3+](https://grafana.com/docs/k6/latest/get-started/installation/) installed
- Node.js (optional, for syntax validation)

## Generated Scripts

- `scripts/purchase-flow.js` — User Path: **Purchase Flow**

## How to Run

```bash
# Basic run (1 VU, 1 iteration)
k6 run scripts/purchase-flow.js

# With environment variables
k6 run \
  --env BASE_URL=https://your-server.com \
  scripts/purchase-flow.js

# With custom VUs and duration
k6 run \
  --vus 10 --duration 5m \
  --env BASE_URL=https://your-server.com \
  scripts/purchase-flow.js
```

## Environment Variables

| Variable | Description | Default |
|----------|-------------|---------|
| `BASE_URL` | Server base URL | (from NeoLoad server config) |
| `USERNAME` | Login username | (if applicable) |
| `PASSWORD` | Login password | (if applicable) |

## Project Structure

```
.
├── scripts/          # K6 test scripts (one per User Path)
├── lib/              # Helper modules
│   └── helpers.js    # Utility functions
├── data/             # CSV/data files (if any)
├── README.md         # This file
└── conversion-report.json  # Detailed conversion report
```

## Conversion Notes

See `conversion-report.json` for a detailed report including:
- Features fully converted
- Features partially converted (with warnings)
- Features not converted (require manual implementation)
- Detected correlations between requests

## Manual Review Checklist

After generation, review the following:

- [ ] Verify BASE_URL and environment variables
- [ ] Check extracted values match expected format
- [ ] Review `TODO` comments in generated scripts
- [ ] Adjust think times if needed
- [ ] Validate check assertions
- [ ] Run with `--http-debug=full` for request/response debugging
