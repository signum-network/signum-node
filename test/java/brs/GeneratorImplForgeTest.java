package brs;

import brs.common.QuickMocker;
import brs.fluxcapacitor.FluxCapacitor;
import brs.fluxcapacitor.FluxValues;
import brs.services.TimeService;
import brs.util.ThreadPool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigInteger;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GeneratorImplForgeTest {

    private static final String SECRET_PHRASE = "forge test";
    private static final int TIP_HEIGHT = 100;
    private static final int TIP_TIMESTAMP = 1_000;

    private final Blockchain blockchain = mock(Blockchain.class);
    private final BlockchainProcessor blockchainProcessor = mock(BlockchainProcessor.class);
    private final TimeService timeService = mock(TimeService.class);
    private GeneratorImpl generator;
    private Runnable generatorThread;

    @BeforeEach
    void setUp() {
        FluxCapacitor fluxCapacitor = QuickMocker.fluxCapacitorEnabledFunctionalities(FluxValues.POC2);
        doReturn(240).when(fluxCapacitor).getValue(FluxValues.BLOCK_TIME);
        when(timeService.getEpochTime()).thenReturn(TIP_TIMESTAMP + 1_000);
        generator = new GeneratorImpl(blockchain, null, null, timeService, fluxCapacitor);

        ThreadPool threadPool = mock(ThreadPool.class);
        generator.generateForBlockchainProcessor(threadPool, blockchainProcessor);
        ArgumentCaptor<Runnable> thread = ArgumentCaptor.forClass(Runnable.class);
        verify(threadPool).scheduleThread(eq("GenerateBlocks"), thread.capture(), eq(500), eq(TimeUnit.MILLISECONDS));
        generatorThread = thread.getValue();
    }

    /** A last block whose base target makes every deadline at most 2 s, so the nonce is due at once. */
    private void tipIs(long id, int height) {
        Block tip = mock(Block.class);
        when(tip.getId()).thenReturn(id);
        when(tip.getHeight()).thenReturn(height);
        when(tip.getTimestamp()).thenReturn(TIP_TIMESTAMP);
        when(tip.getGenerationSignature()).thenReturn(new byte[32]);
        when(tip.getCapacityBaseTarget()).thenReturn(Long.MAX_VALUE);
        when(blockchain.getLastBlock()).thenReturn(tip);
    }

    @Test
    void forge_GivenTheTipTheNonceWasSubmittedFor_GeneratesOnIt() throws Exception {
        // Arrange
        tipIs(1L, TIP_HEIGHT);
        generator.addNonce(SECRET_PHRASE, 7L);

        // Act
        generatorThread.run();

        // Assert
        verify(blockchainProcessor).generateBlock(eq(SECRET_PHRASE), any(), eq(7L), eq(1L), any());
    }

    @Test
    void testForge_GivenDueNonce_PassesItsDeadlineForTheCheckAtTheBlockTimestamp() throws Exception {
        // Arrange
        tipIs(1L, TIP_HEIGHT);
        generator.addNonce(SECRET_PHRASE, 7L);
        BigInteger deadline = generator.getAllGenerators().iterator().next().getDeadline();

        // Act
        generatorThread.run();

        // Assert
        verify(blockchainProcessor).generateBlock(eq(SECRET_PHRASE), any(), eq(7L), eq(1L), eq(deadline));
    }

    @Test
    void forge_GivenTipReplacedAtTheSameHeight_DoesNotGenerateButKeepsTheNonce() throws Exception {
        // Arrange
        tipIs(1L, TIP_HEIGHT);
        generator.addNonce(SECRET_PHRASE, 7L);
        tipIs(2L, TIP_HEIGHT);

        // Act
        generatorThread.run();

        // Assert
        verify(blockchainProcessor, never()).generateBlock(any(), any(), anyLong(), anyLong(), any());
        assertEquals(1, generator.getAllGenerators().size());
    }

    @Test
    void forge_GivenTipPoppedOff_DoesNotGenerateButKeepsTheNonce() throws Exception {
        // Arrange
        tipIs(1L, TIP_HEIGHT);
        generator.addNonce(SECRET_PHRASE, 7L);
        tipIs(3L, TIP_HEIGHT - 1);

        // Act
        generatorThread.run();

        // Assert
        verify(blockchainProcessor, never()).generateBlock(any(), any(), anyLong(), anyLong(), any());
        assertEquals(1, generator.getAllGenerators().size());
    }

    @Test
    void forge_GivenTipPoppedOffForAFailedForkAndRestored_GeneratesOnTheRestoredTip() throws Exception {
        // Arrange: fork processing pops off the own tip, fails on the peer's block, restores the tip
        tipIs(1L, TIP_HEIGHT);
        generator.addNonce(SECRET_PHRASE, 7L);
        tipIs(3L, TIP_HEIGHT - 1);
        generatorThread.run();
        tipIs(4L, TIP_HEIGHT);
        generatorThread.run();
        tipIs(1L, TIP_HEIGHT);

        // Act
        generatorThread.run();

        // Assert
        verify(blockchainProcessor).generateBlock(eq(SECRET_PHRASE), any(), eq(7L), eq(1L), any());
    }

    @Test
    void forge_GivenBlockAtTheNoncesHeight_DropsTheNonce() throws Exception {
        // Arrange: another generator's block was accepted at the height the nonce was for
        tipIs(1L, TIP_HEIGHT);
        generator.addNonce(SECRET_PHRASE, 7L);
        tipIs(5L, TIP_HEIGHT + 1);

        // Act
        generatorThread.run();

        // Assert
        verify(blockchainProcessor, never()).generateBlock(any(), any(), anyLong(), anyLong(), any());
        assertTrue(generator.getAllGenerators().isEmpty());
    }

    @Test
    void forge_GivenBlockAtTheNoncesHeightAndThenTheOldTipRestored_DoesNotGenerate() throws Exception {
        // Arrange
        tipIs(1L, TIP_HEIGHT);
        generator.addNonce(SECRET_PHRASE, 7L);
        tipIs(5L, TIP_HEIGHT + 1);
        generatorThread.run();
        tipIs(1L, TIP_HEIGHT);

        // Act
        generatorThread.run();

        // Assert
        verify(blockchainProcessor, never()).generateBlock(any(), any(), anyLong(), anyLong(), any());
    }

    @Test
    void forge_GivenTipPoppedOffBetweenTheThreadsCheckAndForge_DoesNotGenerate() throws Exception {
        // Arrange
        tipIs(1L, TIP_HEIGHT);
        generator.addNonce(SECRET_PHRASE, 7L);
        Block tip = blockchain.getLastBlock();
        // an older block: measured against its timestamp, any deadline would have passed long ago
        Block poppedTo = mock(Block.class);
        when(poppedTo.getId()).thenReturn(3L);
        when(poppedTo.getTimestamp()).thenReturn(TIP_TIMESTAMP - 100_000);
        when(blockchain.getLastBlock()).thenReturn(tip, poppedTo);

        // Act
        generatorThread.run();

        // Assert
        verify(blockchainProcessor, never()).generateBlock(any(), any(), anyLong(), anyLong(), any());
    }

    @Test
    void addNonce_GivenTipReplacedAtTheSameHeight_ReplacesTheOldNonce() throws Exception {
        // Arrange
        tipIs(1L, TIP_HEIGHT);
        generator.addNonce(SECRET_PHRASE, 7L);
        tipIs(2L, TIP_HEIGHT);

        // Act: the old nonce was submitted for the replaced block, whatever its deadline
        generator.addNonce(SECRET_PHRASE, 8L);
        generatorThread.run();

        // Assert
        assertEquals(1, generator.getAllGenerators().size());
        verify(blockchainProcessor).generateBlock(eq(SECRET_PHRASE), any(), eq(8L), eq(2L), any());
    }
}
