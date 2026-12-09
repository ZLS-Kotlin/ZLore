plugins {
    kotlin("jvm") version "2.5.0" apply false
    id("gg.essential.multi-version.root")
}

preprocess.strictExtraMappings.set(true)
preprocess {
    val fabric26_04_00 = createNode("26.4-fabric", 26_04_00, null)
    val fabric26_03_00 = createNode("26.3-fabric", 26_03_00, null)
	val fabric26_02_00 = createNode("26.2-fabric", 26_02_00, null)

    fabric26_04_00.link(fabric26_03_00)
    fabric26_03_00.link(fabric26_02_00)
}

subprojects {
    afterEvaluate {
        tasks.findByName("preprocessTestCode")?.enabled = false
    }
}
