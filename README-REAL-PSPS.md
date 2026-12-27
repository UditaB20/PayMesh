# PayMesh PSP modes

PayMesh supports simulator mode for local development and Live Sandbox mode for testing PayPal,
Braintree, and Square integrations. Live Sandbox mode sends requests to provider sandbox APIs.

## Simulator mode

The base Compose file selects the local PSP simulator for all three PSP slots. No provider credentials
are needed.

```powershell
docker compose -f infra/docker-compose.yml up -d --build
```

To run the React console too, add the frontend Compose file:

```powershell
docker compose -f infra/docker-compose.yml -f infra/docker-compose.frontend.yml up -d --build
```

Open the console at `http://localhost:5173`.

## Live Sandbox mode

1. Copy the tracked example file and fill in credentials for your provider sandbox accounts.

   ```powershell
   Copy-Item infra/.env.sandbox.example infra/.env.sandbox
   notepad infra/.env.sandbox
   ```

   The local `infra/.env.sandbox` file is ignored by Git. Keep its credentials private.

2. Start the stack with both frontend and sandbox overrides.

   ```powershell
   docker compose -f infra/docker-compose.yml -f infra/docker-compose.frontend.yml -f infra/docker-compose.sandbox.yml --env-file infra/.env.sandbox up -d --build
   ```

3. Confirm the orchestrator selected the real sandbox adapters.

   ```powershell
   docker compose -f infra/docker-compose.yml -f infra/docker-compose.frontend.yml -f infra/docker-compose.sandbox.yml --env-file infra/.env.sandbox logs orchestrator | Select-String "PSP routing adapter"
   ```

   The logs should show `PSP_A -> paypal`, `PSP_B -> braintree`, and `PSP_C -> square`.

The example file lists these required variables with placeholder values:

- `PAYPAL_CLIENT_ID` and `PAYPAL_CLIENT_SECRET`
- `BRAINTREE_MERCHANT_ID`, `BRAINTREE_PUBLIC_KEY`, and `BRAINTREE_PRIVATE_KEY`
- `SQUARE_ACCESS_TOKEN` and `SQUARE_LOCATION_ID`

## Sandbox routing checks

Use the console's `STATIC` routing strategy to control PSP order. These requests contact provider
sandbox APIs.

- `tok_insufficient` exercises a hard decline on PayPal.
- `tok_failover_a` makes PayPal return a soft failure, then lets Braintree process the payment.
- `tok_failover_ab` makes PayPal and Braintree return soft failures, then lets Square process it.

Do not use these flows with production credentials or production endpoints.
