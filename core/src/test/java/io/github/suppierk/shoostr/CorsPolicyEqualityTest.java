package io.github.suppierk.shoostr;

import nl.jqno.equalsverifier.EqualsVerifier;
import nl.jqno.equalsverifier.Warning;
import org.junit.jupiter.api.Test;

class CorsPolicyEqualityTest {
  @Test
  void satisfiesEqualsAndHashCodeContract() {
    EqualsVerifier.forClass(CorsPolicy.class)
        // The wire spelling is derived from exposedHeaders, whose equality ignores case.
        .withIgnoredFields("exposedHeaderValue")
        .withNonnullFields("origins", "methods", "allowedHeaders", "exposedHeaders")
        .suppress(Warning.NONFINAL_FIELDS)
        .verify();
  }
}
