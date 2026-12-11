package dev.lovelace.loveessential.travel;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

/** The pure rules of the traveler's ticket; item handling is covered with a live mock server in WaystonesIntegrationTest. */
class TravelerTicketTest {
  @Test
  void aTripIsFreeForBypassOrATicket() {
    assertTrue(TravelerTicket.freeTrip(true, false));
    assertTrue(TravelerTicket.freeTrip(false, true));
    assertTrue(TravelerTicket.freeTrip(true, true));
    assertFalse(TravelerTicket.freeTrip(false, false));
  }

  @Test
  void aTicketIsSpentOnlyOnRequestAndNeverByBypass() {
    assertTrue(TravelerTicket.spendsTicket(false, true, true));
    assertFalse(TravelerTicket.spendsTicket(false, true, false));
    assertFalse(TravelerTicket.spendsTicket(true, true, true));
    assertFalse(TravelerTicket.spendsTicket(false, false, true));
  }
}
