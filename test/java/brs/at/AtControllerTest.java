package brs.at;

import brs.Asset;
import brs.Constants;
import brs.Signum;
import brs.assetexchange.AssetExchange;
import brs.common.QuickMocker;
import brs.db.store.AssetStore;
import brs.fluxcapacitor.FluxCapacitor;
import brs.fluxcapacitor.FluxValues;
import brs.util.Convert;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class AtControllerTest {
    @Before
    public void setUp() {
        AtTestHelper.setupMocks();
    }

    @After
    public void tearDown() {
        AtTestHelper.closeMocks();
    }

    @Test
    public void testCheckCreationBytes() throws AtException {
        AtTestHelper.clearAddedAts();
        assertEquals(4, AtController.checkCreationBytes(AtTestHelper.HELLO_WORLD_CREATION_BYTES, Integer.MAX_VALUE, 1));
        assertEquals(4, AtController.checkCreationBytes(AtTestHelper.ECHO_CREATION_BYTES, Integer.MAX_VALUE, 1));
        assertEquals(5, AtController.checkCreationBytes(AtTestHelper.TIP_THANKS_CREATION_BYTES, Integer.MAX_VALUE, 1));
    }

    @Test
    public void testRunSteps() {
        AtTestHelper.clearAddedAts();
        AtTestHelper.addHelloWorldAT();
        AtTestHelper.addEchoAT();
        AtTestHelper.addTipThanksAT();
        assertEquals(3, AT.getOrderedATs().size());
        AtBlock atBlock = AtController.getCurrentBlockATs(Integer.MAX_VALUE, Integer.MAX_VALUE, 0L, 0);
        assertNotNull(atBlock);
        assertNotNull(atBlock.getBytesForBlock());
        assertEquals("010000000000000097c1d1e5b25c1d109f2ba522d1dda248020000000000000014ea12712c274caebc49ccd7fff0b0b703000000000000009f1af5443c8d1e7b492f848e91fccb1f", Convert.toHexString(atBlock.getBytesForBlock()));
    }

    @Test
    public void testValidateAts() throws AtException {
        AtTestHelper.clearAddedAts();
        AtTestHelper.addHelloWorldAT();
        AtTestHelper.addEchoAT();
        AtTestHelper.addTipThanksAT();
        assertEquals(3, AT.getOrderedATs().size());
        AtBlock atBlock = AtController.validateATs(Convert.parseHexString("010000000000000097c1d1e5b25c1d109f2ba522d1dda248020000000000000014ea12712c274caebc49ccd7fff0b0b703000000000000009f1af5443c8d1e7b492f848e91fccb1f"), Integer.MAX_VALUE, 0L);
        assertNotNull(atBlock);
        assertEquals(0, atBlock.getTotalAmount());
        assertEquals(5439000, atBlock.getTotalFees());
    }

    @Test
    public void testValidateAtsV3() throws AtException {
        AtTestHelper.clearAddedAts();
        AtTestHelper.addHelloWorldATV3();
        AtTestHelper.addEchoATV3();
        AtTestHelper.addTipThanksATV3();
        assertEquals(3, AT.getOrderedATs().size());
        AtBlock atBlock = AtController.validateATs(Convert.parseHexString("010000000000000097c1d1e5b25c1d109f2ba522d1dda248020000000000000014ea12712c274caebc49ccd7fff0b0b703000000000000009f1af5443c8d1e7b492f848e91fccb1f"), Integer.MAX_VALUE, 0L);
        assertNotNull(atBlock);
        assertEquals(0, atBlock.getTotalAmount());
        assertEquals(7400000, atBlock.getTotalFees());
    }

    private static final long MINTER_ID = 1234L;
    private static final long ASSET_ID = 5678L;
    private static final long CAP = Constants.MAX_ASSET_QUANTITY_QNT;

    @Test
    public void testGetCurrentBlockATs_GivenRunAboveTheMaximumSupply_LeavesTheAtOut() {
        // Arrange
        addMinter(CAP);

        // Act
        AtBlock atBlock = AtController.getCurrentBlockATs(10_000, Integer.MAX_VALUE, 0L, 0);

        // Assert: leaving the AT out is valid for every node, unlike a block with its run
        assertTrue(atBlock.getBytesForBlock() == null || atBlock.getBytesForBlock().length == 0);
    }

    @Test
    public void testGetCurrentBlockATs_GivenRunWithinTheMaximumSupply_IncludesTheAt() {
        // Arrange
        addMinter(CAP / 4);

        // Act
        AtBlock atBlock = AtController.getCurrentBlockATs(10_000, Integer.MAX_VALUE, 0L, 0);

        // Assert
        assertEquals(MINTER_ID, ByteBuffer.wrap(atBlock.getBytesForBlock()).order(ByteOrder.LITTLE_ENDIAN).getLong());
    }

    @Test
    public void testCheckMints_GivenRunAboveTheMaximumSupplyFromHardening_RejectsIt() {
        // Arrange
        AtMachineState state = stateWithMints(CAP, CAP);
        hardeningFrom(500);

        // Act
        AtException e = assertThrows(AtException.class, () -> AtController.checkMints(state, 500));

        // Assert
        assertEquals("AT mints exceed the maximum asset supply", e.getMessage());
    }

    @Test
    public void testCheckMints_GivenRunAboveTheMaximumSupplyBelowHardening_AcceptsIt() throws AtException {
        // Arrange: the existing chain stays valid
        AtMachineState state = stateWithMints(CAP, CAP);
        hardeningFrom(500);

        // Act + Assert: does not throw
        AtController.checkMints(state, 499);
    }

    @Test
    public void testCheckMints_GivenRunWithinTheMaximumSupply_AcceptsIt() throws AtException {
        // Arrange
        AtMachineState state = stateWithMints(CAP);
        hardeningFrom(500);

        // Act + Assert: does not throw
        AtController.checkMints(state, 500);
    }

    /** Adds an AT that mints {@code quantity} of its own asset twice in one run. */
    private static void addMinter(long quantity) {
        AtTestHelper.clearAddedAts();
        AssetStore assetStore = mock(AssetStore.class);
        AssetExchange assetExchange = mock(AssetExchange.class);
        Asset asset = mock(Asset.class);
        when(Signum.getStores().getAssetStore()).thenReturn(assetStore);
        when(Signum.getAssetExchange()).thenReturn(assetExchange);
        when(assetStore.getAsset(ASSET_ID)).thenReturn(asset);
        when(asset.getAccountId()).thenReturn(MINTER_ID);
        when(assetExchange.getAssetCirculatingSupply(asset, false, false)).thenReturn(0L);

        ByteBuffer code = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        code.put(OpCode.E_OP_CODE_SET_VAL).putInt(0).putLong(quantity);
        code.put(OpCode.E_OP_CODE_SET_VAL).putInt(1).putLong(ASSET_ID);
        code.put(OpCode.E_OP_CODE_EXT_FUN_DAT).putShort(OpCode.Set_B1).putInt(0);
        code.put(OpCode.E_OP_CODE_EXT_FUN_DAT).putShort(OpCode.Set_B2).putInt(1);
        code.put(OpCode.E_OP_CODE_EXT_FUN).putShort(OpCode.MINT_ASSET);
        code.put(OpCode.E_OP_CODE_EXT_FUN).putShort(OpCode.MINT_ASSET);
        code.put(OpCode.E_OP_CODE_FIN_IMD);
        byte[] creationBytes = AtTestHelper.getCreationBytes((short) 3, 1, Arrays.copyOf(code.array(), code.position()));
        AT.addAT(MINTER_ID, 1L, "Minter", "mints twice", creationBytes, Integer.MAX_VALUE, 0L);
    }

    private static AtMachineState stateWithMints(long... quantities) {
        AtMachineState state = new AtMachineState(AtApiHelper.getByteArray(MINTER_ID), new byte[8],
                AtTestHelper.HELLO_WORLD_CREATION_BYTES_V3, Integer.MAX_VALUE);
        for (long quantity : quantities) {
            state.addMint(ASSET_ID, 0L, quantity);
        }
        return state;
    }

    private static void hardeningFrom(int height) {
        FluxCapacitor fluxCapacitor = mock(FluxCapacitor.class);
        QuickMocker.enableFrom(fluxCapacitor, FluxValues.HARDENING, height);
        when(Signum.getFluxCapacitor()).thenReturn(fluxCapacitor);
    }
}
