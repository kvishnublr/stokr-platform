package com.stokr.zerodha;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ZerodhaAccountRepository extends JpaRepository<ZerodhaAccount, Long> {

    /** The most recent active Zerodha account (the system uses one). */
    Optional<ZerodhaAccount> findFirstByBrokerNameAndStatusOrderByIdDesc(String brokerName, String status);

    default Optional<ZerodhaAccount> active() {
        return findFirstByBrokerNameAndStatusOrderByIdDesc(ZerodhaAccount.BROKER, "ACTIVE");
    }
}
