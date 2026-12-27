# PayMesh frontend

The React, TypeScript, Vite, and Tailwind console is served at `http://localhost:5173`.

## Run the full stack with Docker Compose

For simulator mode, run:

```powershell
docker compose -f infra/docker-compose.yml -f infra/docker-compose.frontend.yml up -d --build
```

For Live Sandbox mode, follow [README-REAL-PSPS.md](README-REAL-PSPS.md) and include the sandbox
Compose override.

## Run Vite locally

Start the backend Compose stack, then run:

```powershell
cd frontend
npm ci
npm run dev
```

Vite proxies orchestrator and simulator API requests to the local backend services.
