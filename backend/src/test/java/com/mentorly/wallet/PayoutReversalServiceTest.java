package com.mentorly.wallet;

import com.mentorly.user.User;
import com.mentorly.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PayoutReversalServiceTest {

    @Mock
    private WalletLedgerEntryRepository ledgerRepository;
    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private PayoutReversalService service;

    @Test
    void reversesFailedPayoutOnce() {
        User user = new User();
        user.setId(7L);
        WalletLedgerEntry payout = payout(user);
        when(ledgerRepository.findById(10L)).thenReturn(Optional.of(payout));
        when(userRepository.findByIdWithLock(7L)).thenReturn(Optional.of(user));
        when(ledgerRepository.findByIdWithLock(10L)).thenReturn(Optional.of(payout));
        when(ledgerRepository.existsByReferenceTypeAndReferenceId("PAYOUT_REVERSAL", 10L))
                .thenReturn(false);
        when(ledgerRepository.findFirstByUserIdOrderByCreatedAtDescIdDesc(7L))
                .thenReturn(Optional.of(payout));

        service.reverseFailedPayout(10L, "failed");
        service.reverseFailedPayout(10L, "failed");

        verify(ledgerRepository, times(2)).findByIdWithLock(10L);
        verify(ledgerRepository, times(1)).save(argThat(entry ->
                entry.getType() == WalletTransactionType.REFUND
                        && entry.getReferenceId().equals(10L)));
    }

    private static WalletLedgerEntry payout(User user) {
        WalletLedgerEntry payout = new WalletLedgerEntry();
        payout.setId(10L);
        payout.setUser(user);
        payout.setType(WalletTransactionType.WITHDRAWAL);
        payout.setAmount(new BigDecimal("-20.00"));
        payout.setBalanceAfter(new BigDecimal("80.00"));
        payout.setCurrency("INR");
        payout.setDescription("withdrawal");
        payout.setPayoutStatus(PayoutStatus.PROCESSING);
        return payout;
    }
}
