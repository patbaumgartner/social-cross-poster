package com.patbaumgartner.socialcrossposter.accounts;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds the versioned secret-encryption key from the environment. Missing or malformed
 * key material fails startup closed in {@link SecretCipher}.
 */
@Configuration
@EnableConfigurationProperties(SecretsProperties.class)
public class SecretsConfig {

}
