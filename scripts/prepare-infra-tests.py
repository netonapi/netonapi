"""Install the system migration prerequisite in the pinned infra test fixtures only."""
from pathlib import Path

infra = Path(__file__).resolve().parents[3] / "Neton/neton-application-module-infra/src/commonTest/kotlin"
for name in ("event/PostgresDomainEventStoreDbTest.kt", "logic/MediaLogicDbTest.kt"):
    file = infra / name
    source = file.read_text()
    original = "MigrationCommand.UP, InfraMigrationResources.sources"
    complete = "MigrationCommand.UP, init.generated.SystemMigrationResources.sources + InfraMigrationResources.sources"
    if complete in source:
        continue
    if source.count(original) != 1:
        raise SystemExit(f"Unexpected migration fixture in {file}")
    file.write_text(source.replace(original, complete))

# The probe used to signal the test before the delivery UPDATE was visible.
# Publish its completion only after the awaited write, keeping the 1 s deadline.
event = infra / "event/PostgresDomainEventStoreDbTest.kt"
before = "claimed += it.payload; store.markDelivered(it.id, it.claimToken, 2_000L)"
after = "store.markDelivered(it.id, it.claimToken, 2_000L); claimed += it.payload"
source = event.read_text()
if before in source:
    event.write_text(source.replace(before, after))
elif after not in source:
    raise SystemExit("Unexpected event delivery fixture")
