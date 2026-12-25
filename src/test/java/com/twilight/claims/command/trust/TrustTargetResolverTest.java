package com.twilight.claims.command.trust;

import org.junit.jupiter.api.Test;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class TrustTargetResolverTest {
    @Test void revocationUsesStoredMembershipEvenWhenNameWasReused() {
        var old=UUID.randomUUID();
        var replacement=UUID.randomUUID();
        assertNull(TrustTargetResolver.revoke(replacement,Set.of(old)));
        assertEquals(old,TrustTargetResolver.revoke(old,Set.of(old)).id());
        assertNotEquals(TrustTargetResolver.member("Alex",old),TrustTargetResolver.member("Alex",replacement));
        assertEquals(old.toString(),TrustTargetResolver.member(null,old));
    }
}
