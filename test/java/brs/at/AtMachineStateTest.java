package brs.at;

import brs.Constants;
import brs.TransactionType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AtMachineStateTest {

    private static final long ASSET_ID = 5678L;
    private static final long CAP = Constants.MAX_ASSET_QUANTITY_QNT;

    private AtMachineState state;

    @BeforeEach
    void setUp() {
        AtTestHelper.setupMocks();
        state = new AtMachineState(AtApiHelper.getByteArray(1234L), new byte[8],
                AtTestHelper.HELLO_WORLD_CREATION_BYTES_V3, Integer.MAX_VALUE);
    }

    @AfterEach
    void tearDown() {
        AtTestHelper.closeMocks();
    }

    @Test
    void mintsExceedMaxSupply_GivenMintsUpToTheMaximumSupply_ReturnsFalse() {
        // Arrange
        state.addMint(ASSET_ID, 100L, CAP - 300);
        state.addMint(ASSET_ID, 100L, 200);

        // Act + Assert
        assertFalse(state.mintsExceedMaxSupply());
    }

    @Test
    void mintsExceedMaxSupply_GivenMintsThatTogetherExceedTheMaximumSupply_ReturnsTrue() {
        // Arrange: each mint fits the supply stored before the run, both together do not
        state.addMint(ASSET_ID, 0L, CAP);
        state.addMint(ASSET_ID, 0L, CAP - 1);

        // Act + Assert
        assertTrue(state.mintsExceedMaxSupply());
    }

    @Test
    void mintsExceedMaxSupply_GivenMintsBeyondTheLongRange_ReturnsTrue() {
        // Arrange: 93 * 10^17 > Long.MAX_VALUE
        for (int i = 0; i < 93; i++) {
            state.addMint(ASSET_ID, 0L, CAP);
        }

        // Act + Assert
        assertTrue(state.mintsExceedMaxSupply());
    }

    @Test
    void mintsExceedMaxSupply_GivenMintsOfDifferentAssets_ChecksEachAsset() {
        // Arrange
        state.addMint(ASSET_ID, 0L, CAP);
        state.addMint(ASSET_ID + 1, 0L, CAP);

        // Act + Assert
        assertFalse(state.mintsExceedMaxSupply());
    }

    @Test
    void clearLists_GivenMintsOfThePreviousRun_ForgetsThem() {
        // Arrange
        state.addMint(ASSET_ID, 0L, CAP);
        state.addMint(ASSET_ID, 0L, CAP);

        // Act
        state.clearLists();

        // Assert
        assertFalse(state.mintsExceedMaxSupply());
    }

    @Test
    void addTransaction_GivenMintsBeyondTheLongRange_MergesThemIntoANegativeQuantity() {
        // Arrange: the merge itself is unchanged, which is why the run's mints are tracked exactly
        byte[] atId = state.getId();

        // Act
        for (int i = 0; i < 93; i++) {
            state.addTransaction(new AtTransaction(TransactionType.ColoredCoins.ASSET_MINT, atId, null, 0L,
                    ASSET_ID, CAP, null));
        }

        // Assert
        assertTrue(state.getTransactions().iterator().next().getQuantity() < 0);
    }
}
