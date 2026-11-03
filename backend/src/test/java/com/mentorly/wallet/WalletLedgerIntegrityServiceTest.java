package com.mentorly.wallet;

import com.mentorly.user.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WalletLedgerIntegrityServiceTest {

    @Mock
    private WalletLedgerEntryRepository ledgerRepository;

    @InjectMocks
    private WalletLedgerIntegrityService service;

    @Test
    void cleanLedgerPasses() {
        when(ledgerRepository.findByUserIdOrderByCreatedAtAscIdAsc(1L))
                .thenReturn(List.of(entry(1L, "10.00", "10.00"), entry(2L, "-3.00", "7.00")));

        var report = service.reconcileUser(1L);

        assertTrue(report.valid());
        assertTrue(report.violations().isEmpty());
    }

    @Test
    void corruptedLedgerIsReported() {
        when(ledgerRepository.findByUserIdOrderByCreatedAtAscIdAsc(1L))
                .thenReturn(List.of(entry(1L, "10.00", "10.00"), entry(2L, "-3.00", "9.00")));

        var report = service.reconcileUser(1L);

        assertFalse(report.valid());
        assertEquals("CHAIN_MISMATCH", report.violations().get(0).type());
    }

    private static WalletLedgerEntry entry(Long id, String amount, String balance) {
        WalletLedgerEntry entry = new WalletLedgerEntry();
        entry.setId(id);
        entry.setUser(new User());
        entry.setType(WalletTransactionType.CREDIT);
        entry.setAmount(new BigDecimal(amount));
        entry.setBalanceAfter(new BigDecimal(balance));
        entry.setCurrency("INR");
        entry.setDescription("test");
        return entry;
    }
}
