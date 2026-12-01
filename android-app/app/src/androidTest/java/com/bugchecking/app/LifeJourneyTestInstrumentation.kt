package com.bugchecking.app

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.junit.runner.JUnitCore
import org.junit.runner.Description
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener

/** Runs the SQLite suite without installing an additional Android test framework. */
class LifeJourneyTestInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        super.onStart()
        LifeJourneySqliteTest.context = targetContext
        LifeJourneySqliteTest.fixtureContext = context
        val failed = mutableSetOf<Description>()
        val outcomes = mutableListOf<String>()
        val junit = JUnitCore()
        junit.addListener(object : RunListener() {
            override fun testFailure(failure: Failure) {
                failed += failure.description
            }

            override fun testFinished(description: Description) {
                outcomes += "${description.methodName}: ${if (description in failed) "FAIL" else "PASS"}"
            }
        })
        val result = junit.run(LifeJourneySqliteTest::class.java)
        val report = buildString {
            appendLine("SQLite tests: ${result.runCount}, failures: ${result.failureCount}")
            outcomes.forEach { appendLine(it) }
            result.failures.forEach { appendLine(it.trace) }
        }
        finish(if (result.wasSuccessful()) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("stream", report) })
    }
}
