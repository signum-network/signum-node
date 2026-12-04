package brs.at;

import brs.Asset;
import brs.Constants;
import brs.Signum;
import brs.assetexchange.AssetExchange;
import brs.db.store.AssetStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AtApiPlatformImplTest {

    private static final long AT_ID = 1234L;
    private static final long ASSET_ID = 5678L;
    private static final long CAP = Constants.MAX_ASSET_QUANTITY_QNT;

    private final AssetExchange assetExchange = mock(AssetExchange.class);
    private final Asset asset = mock(Asset.class);
    private final AtMachineState state = mock(AtMachineState.class);

    @BeforeEach
    void setUp() {
        AtTestHelper.setupMocks();
        AssetStore assetStore = mock(AssetStore.class);
        when(Signum.getStores().getAssetStore()).thenReturn(assetStore);
        when(Signum.getAssetExchange()).thenReturn(assetExchange);
        when(assetStore.getAsset(ASSET_ID)).thenReturn(asset);
        when(asset.getAccountId()).thenReturn(AT_ID);
        when(state.getVersion()).thenReturn((short) 3);
        when(state.getHeight()).thenReturn(Integer.MAX_VALUE);
        when(state.getId()).thenReturn(AtApiHelper.getByteArray(AT_ID));
        when(state.getB2()).thenReturn(AtApiHelper.getByteArray(ASSET_ID));
    }

    @AfterEach
    void tearDown() {
        AtTestHelper.closeMocks();
    }

    private void mint(long circulatingSupply, long quantity) {
        when(assetExchange.getAssetCirculatingSupply(asset, false, false)).thenReturn(circulatingSupply);
        when(state.getB1()).thenReturn(AtApiHelper.getByteArray(quantity));
        AtApiPlatformImpl.getInstance().mintAsset(state);
    }

    @Test
    void mintAsset_GivenMintWithinTheMaximumSupply_RecordsItWithTheSupplyItWasCheckedAgainst() {
        // Act
        mint(100L, CAP - 100);

        // Assert
        verify(state).addTransaction(any());
        verify(state).addMint(ASSET_ID, 100L, CAP - 100);
    }

    @Test
    void mintAsset_GivenMintAboveTheMaximumSupply_SkipsItAsBefore() {
        // Act
        mint(100L, CAP);

        // Assert
        verify(state, never()).addTransaction(any());
        verify(state, never()).addMint(anyLong(), anyLong(), anyLong());
    }
}
