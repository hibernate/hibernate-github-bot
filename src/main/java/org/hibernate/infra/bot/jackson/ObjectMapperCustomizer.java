package org.hibernate.infra.bot.jackson;

import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;

import io.quarkiverse.githubapp.runtime.UtilsProducer;
import io.quarkus.runtime.Startup;

@Singleton
@Startup
public class ObjectMapperCustomizer {

	// GitHub App still injects Jackson 2 mappers, while Quarkus provides Jackson 3.
	@Produces
	@Singleton
	ObjectMapper githubJsonMapper() {
		return new ObjectMapper()
				.disable( DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES )
				.registerModule( new Jdk8Module() );
	}

	@Inject
	public void configureYamlMapper(@UtilsProducer.Yaml ObjectMapper yamlMapper) {
		yamlMapper.registerModule( new Jdk8Module() );
	}
}
