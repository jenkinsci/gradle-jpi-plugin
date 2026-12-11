package org.jenkinsci.gradle.plugins.jpi2;

import java.io.IOException;
import java.time.Duration;

/** A launch-time boundary whose members remain owned after their parents exit. */
interface JenkinsProcessContainment {
    void stop(Duration timeout) throws IOException;
}
