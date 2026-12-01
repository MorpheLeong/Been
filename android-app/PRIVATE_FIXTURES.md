# External test fixtures

All test resources/Android test assets are intentionally outside Git. Set BEEN_PRIVATE_FIXTURES to the local directory with unit/life-journey and android subdirectories. The Gradle build declares exact SHA-256 values and fails tests/assets packaging when missing or changed; no data is downloaded or substituted. The research evidence/private-fixture-manifest.json records source provenance. Never add databases or private fixtures to Git.
[简体中文](PRIVATE_FIXTURES.zh_CN.md)
