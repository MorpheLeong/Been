# 私有测试夹具

真实来源的测试资源不进入Git。运行测试前设置 BEEN_PRIVATE_FIXTURES，指向包含 unit/life-journey 与 android 子目录的本地文件夹。Gradle校验每个文件固定SHA-256；缺失或内容变化立即失败，不下载、不回退到其他数据。外部研究目录 evidence/private-fixture-manifest.json 记录来源与哈希。APK、数据库及私人数据不得提交。
[English](PRIVATE_FIXTURES.md)
