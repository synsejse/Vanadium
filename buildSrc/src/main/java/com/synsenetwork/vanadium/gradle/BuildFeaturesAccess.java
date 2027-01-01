package com.synsenetwork.vanadium.gradle;

import org.gradle.api.configuration.BuildFeatures;

import javax.inject.Inject;

/** The way of a build script to Gradle's {@link BuildFeatures}, which Gradle only injects. */
public interface BuildFeaturesAccess {
    @Inject
    BuildFeatures getFeatures();
}
