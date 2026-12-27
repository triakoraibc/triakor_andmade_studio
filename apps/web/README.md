# HumanCraft Studio Web Client

The React 19/Vite client is built with:

```powershell
npm run build
```

The production build passed in the P0 regression. The client targets the versioned platform API; API authentication uses signed JWT role and tenant-membership claims.

P0 remains **NOT CERTIFIED**. The live outbox-to-RabbitMQ-to-image-worker path is implemented and verified, but the final Android regression failed from host native-memory pressure and outage/object-backup/audit/production-storage checks remain open. See [the certification report](../../P0_CERTIFICATION.md).
