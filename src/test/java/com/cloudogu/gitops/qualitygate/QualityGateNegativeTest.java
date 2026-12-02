package com.cloudogu.gitops.qualitygate;

import org.junit.jupiter.api.Test;

class QualityGateNegativeTest {

	@Test
	void shouldTriggerQualityGate() {
		String value = "sonarqube";
		value.length();
	}
}