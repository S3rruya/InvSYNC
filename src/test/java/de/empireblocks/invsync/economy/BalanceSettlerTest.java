/*
 * InvSYNC - Cross-server player data synchronisation over MySQL
 * Copyright (C) 2026  LucasTHCR
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package de.empireblocks.invsync.economy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The settle loop is the part of economy sync that decides whether money
 * survives a server switch. It is hammered against an economy plugin that
 * behaves as badly as real ones do.
 */
class BalanceSettlerTest {

    private static final BigDecimal TOLERANCE = new BigDecimal("0.0001");
    private static final UUID PLAYER = UUID.randomUUID();
    private static final String NAME = "Steve";

    /**
     * An economy plugin that loads its account after a delay and then writes its
     * own value over whatever is there, which is exactly the race that makes a
     * single write unreliable.
     */
    private static final class FakeEconomy implements EconomyBridge {

        private final int ticksUntilLoaded;
        private final BigDecimal ownValue;
        private final boolean overwriteOnLoad;

        private int calls;
        private boolean loaded;
        private BigDecimal balance = BigDecimal.ZERO;
        int writes;

        FakeEconomy(int ticksUntilLoaded, BigDecimal ownValue, boolean overwriteOnLoad) {
            this.ticksUntilLoaded = ticksUntilLoaded;
            this.ownValue = ownValue;
            this.overwriteOnLoad = overwriteOnLoad;
        }

        private void tick() {
            calls++;
            if (!loaded && calls > ticksUntilLoaded) {
                loaded = true;
                if (overwriteOnLoad) {
                    balance = ownValue; // the late load clobbers our write
                }
            }
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public boolean hasAccount(UUID uuid, String name) {
            tick();
            return loaded;
        }

        @Override
        public BigDecimal balance(UUID uuid, String name) {
            return loaded ? balance : null;
        }

        @Override
        public boolean setBalance(UUID uuid, String name, BigDecimal target) {
            if (!loaded) {
                return false;
            }
            writes++;
            balance = target;
            return true;
        }

        @Override
        public String currency() {
            return "Coins";
        }
    }

    @Test
    @DisplayName("a balance written before the account loads is corrected afterwards")
    void lateAccountLoadIsCorrected() {
        FakeEconomy economy = new FakeEconomy(3, new BigDecimal("999.00"), true);
        BalanceSettler settler = new BalanceSettler(economy, TOLERANCE, 20);
        BigDecimal target = new BigDecimal("1234.5600");

        BalanceSettler.Outcome outcome = BalanceSettler.Outcome.RETRY;
        for (int i = 0; i < 20 && outcome == BalanceSettler.Outcome.RETRY; i++) {
            outcome = settler.attempt(PLAYER, NAME, target);
        }
        assertEquals(BalanceSettler.Outcome.SETTLED, outcome);
        assertEquals(0, economy.balance.compareTo(target), "final balance was " + economy.balance);
    }

    @Test
    @DisplayName("1000 randomised load delays all end settled or explicitly given up, never silently wrong")
    void randomisedLoadTimingNeverEndsWrong() {
        Random random = new Random(20260807L);
        int settled = 0;
        int gaveUp = 0;

        for (int round = 0; round < 1000; round++) {
            int delay = random.nextInt(15);
            int maxAttempts = 10;
            BigDecimal target = new BigDecimal(random.nextInt(1_000_000) + "." + (10 + random.nextInt(89)));
            FakeEconomy economy = new FakeEconomy(delay, new BigDecimal("42.00"), random.nextBoolean());
            BalanceSettler settler = new BalanceSettler(economy, TOLERANCE, maxAttempts);

            BalanceSettler.Outcome outcome = BalanceSettler.Outcome.RETRY;
            for (int i = 0; i < maxAttempts && outcome == BalanceSettler.Outcome.RETRY; i++) {
                outcome = settler.attempt(PLAYER, NAME, target);
            }

            if (outcome == BalanceSettler.Outcome.SETTLED) {
                settled++;
                assertEquals(0, economy.balance.compareTo(target),
                        "round " + round + " reported settled but the balance is " + economy.balance);
            } else {
                gaveUp++;
                // Giving up is allowed. Reporting success while wrong is not.
                assertEquals(BalanceSettler.Outcome.GAVE_UP, outcome, "round " + round);
            }
        }
        assertTrue(settled > 0, "the fixture never settled, the test would prove nothing");
        assertTrue(settled + gaveUp == 1000);
        // A delay beyond the attempt budget must be the only reason to give up.
        assertTrue(gaveUp < settled, "gave up " + gaveUp + " of 1000, the budget looks too small");
    }

    @Test
    @DisplayName("a balance that already matches is left alone, no economy events fired")
    void matchingBalanceIsNotRewritten() {
        FakeEconomy economy = new FakeEconomy(0, BigDecimal.ZERO, false);
        economy.hasAccount(PLAYER, NAME); // let it load
        economy.setBalance(PLAYER, NAME, new BigDecimal("500.00"));
        int writesBefore = economy.writes;

        BalanceSettler settler = new BalanceSettler(economy, TOLERANCE, 5);
        assertEquals(BalanceSettler.Outcome.SETTLED, settler.attempt(PLAYER, NAME, new BigDecimal("500.0000")));
        assertEquals(writesBefore, economy.writes, "an unchanged balance must not fire a transaction");
    }

    @Test
    @DisplayName("differences below the tolerance count as equal, so rounding does not loop forever")
    void toleranceAbsorbsRounding() {
        FakeEconomy economy = new FakeEconomy(0, BigDecimal.ZERO, false);
        economy.hasAccount(PLAYER, NAME);
        economy.setBalance(PLAYER, NAME, new BigDecimal("100.00001"));
        int writesBefore = economy.writes;

        BalanceSettler settler = new BalanceSettler(economy, TOLERANCE, 5);
        assertEquals(BalanceSettler.Outcome.SETTLED, settler.attempt(PLAYER, NAME, new BigDecimal("100.00")));
        assertEquals(writesBefore, economy.writes);
    }

    @Test
    @DisplayName("an account that never loads ends in give up, not in a wrong balance")
    void accountThatNeverLoadsGivesUp() {
        FakeEconomy economy = new FakeEconomy(Integer.MAX_VALUE, BigDecimal.ZERO, false);
        BalanceSettler settler = new BalanceSettler(economy, TOLERANCE, 5);

        BalanceSettler.Outcome outcome = BalanceSettler.Outcome.RETRY;
        for (int i = 0; i < 5; i++) {
            outcome = settler.attempt(PLAYER, NAME, new BigDecimal("77.00"));
        }
        assertEquals(BalanceSettler.Outcome.GAVE_UP, outcome);
        assertEquals(0, economy.writes, "nothing may be written while the account is not loaded");
    }

    @Test
    @DisplayName("no stored balance means the economy is not touched at all")
    void missingBalanceIsNoOp() {
        FakeEconomy economy = new FakeEconomy(0, BigDecimal.ZERO, false);
        BalanceSettler settler = new BalanceSettler(economy, TOLERANCE, 5);
        assertEquals(BalanceSettler.Outcome.SETTLED, settler.attempt(PLAYER, NAME, null));
        assertEquals(0, economy.writes);
    }
}
