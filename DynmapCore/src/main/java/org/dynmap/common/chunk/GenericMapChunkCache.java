package org.dynmap.common.chunk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.ListIterator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import org.dynmap.DynmapChunk;
import org.dynmap.DynmapCore;
import org.dynmap.DynmapWorld;
import org.dynmap.common.BiomeMap;
import org.dynmap.common.chunk.GenericChunkCache.ChunkCacheRec;
import org.dynmap.hdmap.HDBlockModels;
import org.dynmap.renderer.DynmapBlockState;
import org.dynmap.renderer.RenderPatchFactory;
import org.dynmap.utils.BlockStep;
import org.dynmap.utils.DataBitsPacked;
import org.dynmap.utils.DynIntHashMap;
import org.dynmap.utils.MapChunkCache;
import org.dynmap.utils.MapIterator;
import org.dynmap.utils.VisibilityLimit;

/**
 * Abstract container for handling map cache and map iterator, using DynmapChunks
 */
public abstract class GenericMapChunkCache extends MapChunkCache {
	protected DynmapWorld dw;
	private int nsect;
	private int sectoff;	// Offset for sake of negative section indexes
	private List<DynmapChunk> chunks;
	private ListIterator<DynmapChunk> iterator;
	private int x_min, x_max, z_min, z_max;
	private int x_dim;
	private HiddenChunkStyle hidestyle = HiddenChunkStyle.FILL_AIR;
	private List<VisibilityLimit> visible_limits = null;
	private List<VisibilityLimit> hidden_limits = null;
	private boolean isempty = true;
	private int snapcnt;
	private GenericChunk[] snaparray; /* Index = (x-x_min) + ((z-z_min)*x_dim) */
	private boolean[][] isSectionNotEmpty; /* Indexed by snapshot index, then by section index */
	private final AtomicInteger loadingChunks = new AtomicInteger(0); //the amount of threads loading chunks at this moment, used by async loading

	private static final BlockStep unstep[] = { BlockStep.X_MINUS, BlockStep.Y_MINUS, BlockStep.Z_MINUS,
			BlockStep.X_PLUS, BlockStep.Y_PLUS, BlockStep.Z_PLUS };

	// Biome Blend radius of the vanilla client (Options.biomeBlendRadius, default 2 = 5x5)
	private static final int BIOME_BLEND_RADIUS = 2;
	private enum BlendType {
		GRASS, FOLIAGE, SWAMP, WATER, COLORMAP
	}
	private static final int ZOOM_CACHE_BITS = 10;
	private static final int ZOOM_CACHE_SIZE = 1 << ZOOM_CACHE_BITS;
	private boolean useBiomeZoom;
	private long biomeZoomSeed;

	// Same as LinearCongruentialGenerator.next
	private static long lcgNext(long rval, long c) {
		rval *= rval * 6364136223846793005L + 1442695040888963407L;
		return rval + c;
	}

	// Same as BiomeManager.getFiddle
	private static double getFiddle(long rval) {
		double uniform = Math.floorMod(rval >> 24, 1024L) / 1024.0;
		return (uniform - 0.5) * 0.9;
	}

	// Same as BiomeManager.getFiddledDistance
	private static double getFiddledDistance(long seed, int xRandom, int yRandom, int zRandom, double distanceX,
			double distanceY, double distanceZ) {
		long rval = seed;
		rval = lcgNext(rval, xRandom);
		rval = lcgNext(rval, yRandom);
		rval = lcgNext(rval, zRandom);
		rval = lcgNext(rval, xRandom);
		rval = lcgNext(rval, yRandom);
		rval = lcgNext(rval, zRandom);
		double fiddleX = getFiddle(rval);
		rval = lcgNext(rval, seed);
		double fiddleY = getFiddle(rval);
		rval = lcgNext(rval, seed);
		double fiddleZ = getFiddle(rval);
		double dz = distanceZ + fiddleZ;
		double dy = distanceY + fiddleY;
		double dx = distanceX + fiddleX;
		return dz * dz + dy * dy + dx * dx;
	}

	/**
	 * Iterator for traversing map chunk cache (base is for non-snapshot)
	 */
	public class OurMapIterator implements MapIterator {
		private int x, y, z, chunkindex, bx, bz;
		private GenericChunk snap;
		private BlockStep laststep;
		private DynmapBlockState blk;
		private final int worldheight;
		private final int ymin;
		private final int sealevel;
		private final long[] zoomCacheKey = new long[ZOOM_CACHE_SIZE];
		private final BiomeMap[] zoomCacheVal = new BiomeMap[ZOOM_CACHE_SIZE];
		private int blendX, blendY, blendZ, blendResult;
		private BlendType blendType;
		private int[] blendMap, blendSwampMap;

		OurMapIterator(int x0, int y0, int z0) {
			initialize(x0, y0, z0);
			worldheight = dw.worldheight;
			ymin = dw.minY;
			sealevel = dw.sealevel;
		}

		@Override
		public final void initialize(int x0, int y0, int z0) {
			this.x = x0;
			this.y = y0;
			this.z = z0;
			this.chunkindex = ((x >> 4) - x_min) + (((z >> 4) - z_min) * x_dim);
			this.bx = x & 0xF;
			this.bz = z & 0xF;

			if ((chunkindex >= snapcnt) || (chunkindex < 0)) {
				snap = getEmpty();
			} else {
				snap = snaparray[chunkindex];
			}

			laststep = BlockStep.Y_MINUS;

			if ((y >= ymin) && (y < worldheight)) {
				blk = null;
			} else {
				blk = DynmapBlockState.AIR;
			}
		}

		@Override
		public int getBlockSkyLight() {
			try {
				return snap.getBlockSkyLight(bx, y, bz);
			} catch (ArrayIndexOutOfBoundsException aioobx) {
				return 15;
			}
		}

		@Override
		public final int getBlockEmittedLight() {
			try {
				return snap.getBlockEmittedLight(bx, y, bz);
			} catch (ArrayIndexOutOfBoundsException aioobx) {
				return 0;
			}
		}
		@Override
	    /**
	     * Get block sky and emitted light, relative to current coordinate
	     * @return (emitted light * 256) + sky light
	     */
	    public final int getBlockLight(BlockStep step) {
			int emit = 0, sky = 15;
			GenericChunkSection sect;
			if (step.yoff != 0) {	// Y coord - snap is valid already
				int ny = y + step.yoff;
				sect = snap.getSection(ny);
				emit = sect.emitted.getLight(x, ny, z);
				sky = sect.sky.getLight(x, ny, z);
			}
			else {
				int nx = x + step.xoff;
				int nz = z + step.zoff;
				int nchunkindex = ((nx >> 4) - x_min) + (((nz >> 4) - z_min) * x_dim);
				if ((nchunkindex < snapcnt) && (nchunkindex >= 0)) {
					sect = snaparray[nchunkindex].getSection(y);
					emit = sect.emitted.getLight(nx, y, nz);
					sky = sect.sky.getLight(nx, y, nz);
				}			
			}
			return (emit << 8) + sky;
		}
		@Override
	    /**
	     * Get block sky and emitted light, relative to current coordinate
	     * @return (emitted light * 256) + sky light
	     */
	    public final int getBlockLight(int xoff, int yoff, int zoff) {
			int emit = 0, sky = 15;
			int nx = x + xoff;
			int ny = y + yoff;
			int nz = z + zoff;
			GenericChunkSection sect;
			int nchunkindex = ((nx >> 4) - x_min) + (((nz >> 4) - z_min) * x_dim);
			if ((nchunkindex < snapcnt) && (nchunkindex >= 0)) {
				sect = snaparray[nchunkindex].getSection(ny);
				emit = sect.emitted.getLight(nx, ny, nz);
				sky = sect.sky.getLight(nx, ny, nz);
			}			
			return (emit << 8) + sky;
		}

		@Override
		public final BiomeMap getBiome() {
			try {
				return snap.getBiome(bx, y, bz);
			} catch (Exception ex) {
				return BiomeMap.NULL;
			}
		}

		private BiomeMap getBiomeRel(int dx, int dz) {
			int nx = x + dx;
			int nz = z + dz;
			int nchunkindex = ((nx >> 4) - x_min) + (((nz >> 4) - z_min) * x_dim);
			if ((nchunkindex >= snapcnt) || (nchunkindex < 0)) {
				return BiomeMap.NULL;
			} else {
				return snaparray[nchunkindex].getBiome(nx, y, nz);
			}
		}
		
		/**
		 * Noise biome (4x4x4 cell) at the given quart coordinates, like ChunkAccess.getNoiseBiome (Y clamped to the world)
		 */
		private BiomeMap getNoiseBiome(int qx, int qy, int qz) {
			int nx = qx << 2;
			int nz = qz << 2;
			int cx = nx >> 4;
			int cz = nz >> 4;
			if ((cx < x_min) || (cx > x_max) || (cz < z_min) || (cz > z_max)) {
				return BiomeMap.NULL;
			}
			int ny = Math.max(ymin, Math.min(worldheight - 1, qy << 2));
			GenericChunk c = snaparray[(cx - x_min) + ((cz - z_min) * x_dim)];
			return (c != null) ? c.getBiome(nx, ny, nz) : BiomeMap.NULL;
		}

		/**
		 * Biome of a block as seen by the client: same as BiomeManager.getBiome, which picks one of the 8 surrounding
		 * noise biomes using seeded jitter, so biome borders are not aligned on the 4x4 grid
		 */
		private BiomeMap getZoomedBiome(int bx, int by, int bz) {
			long key = (((long) (bx & 0x3FFFFFF)) << 38) | (((long) (bz & 0x3FFFFFF)) << 12) | (by & 0xFFF);
			// Fibonacci hashing: the top bits of the product depend on every bit of the key, so the 25 blocks of a
			// blend square land in different slots (the low bits of x and z alone would map them to one slot)
			int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> (64 - ZOOM_CACHE_BITS));
			BiomeMap bm = zoomCacheVal[slot];
			if ((bm != null) && (zoomCacheKey[slot] == key)) {
				return bm;
			}
			int absX = bx - 2;
			int absY = by - 2;
			int absZ = bz - 2;
			int parentX = absX >> 2;
			int parentY = absY >> 2;
			int parentZ = absZ >> 2;
			double fractX = (absX & 3) / 4.0;
			double fractY = (absY & 3) / 4.0;
			double fractZ = (absZ & 3) / 4.0;
			int minI = 0;
			double minDist = Double.POSITIVE_INFINITY;
			for (int i = 0; i < 8; i++) {
				boolean xEven = (i & 4) == 0;
				boolean yEven = (i & 2) == 0;
				boolean zEven = (i & 1) == 0;
				double d = getFiddledDistance(biomeZoomSeed, xEven ? parentX : parentX + 1, yEven ? parentY : parentY + 1,
						zEven ? parentZ : parentZ + 1, xEven ? fractX : fractX - 1.0, yEven ? fractY : fractY - 1.0,
						zEven ? fractZ : fractZ - 1.0);
				if (minDist > d) {
					minI = i;
					minDist = d;
				}
			}
			bm = getNoiseBiome((minI & 4) == 0 ? parentX : parentX + 1, (minI & 2) == 0 ? parentY : parentY + 1,
					(minI & 1) == 0 ? parentZ : parentZ + 1);
			zoomCacheKey[slot] = key;
			zoomCacheVal[slot] = bm;
			return bm;
		}

		private BiomeMap getBlendBiome(int dx, int dz) {
			if (useBiomeZoom) {
				int nx = x + dx;
				int nz = z + dz;
				int cx = nx >> 4;
				int cz = nz >> 4;
				if ((cx < x_min) || (cx > x_max) || (cz < z_min) || (cz > z_max)) {
					return BiomeMap.NULL;
				}
				GenericChunk c = snaparray[(cx - x_min) + ((cz - z_min) * x_dim)];
				if (c == null) {
					return BiomeMap.NULL;
				}
				// Since 26.4 the zoom is applied when the chunk is generated: read the biome of the block
				if (c.biomesPerBlock) {
					return c.getBiome(nx, y, nz);
				}
				return getZoomedBiome(nx, y, nz);
			}
			return getBiomeRel(dx, dz);
		}

		/**
		 * Average of the biome colors over a (2r+1)x(2r+1) square, as ClientLevel.calculateBlockTint does with the
		 * default Biome Blend setting. Texels of the same block share the result, so the last one is cached.
		 */
		private int getBlendedColor(BlendType type, int[] colormap, int[] swampmap) {
			if ((blendX == x) && (blendY == y) && (blendZ == z) && (blendType == type) && (blendMap == colormap)
					&& (blendSwampMap == swampmap)) {
				return blendResult;
			}
			int mult = 0xFFFFFF;
			try {
				int raccum = 0;
				int gaccum = 0;
				int baccum = 0;
				int cnt = 0;
				for (int dx = -BIOME_BLEND_RADIUS; dx <= BIOME_BLEND_RADIUS; dx++) {
					for (int dz = -BIOME_BLEND_RADIUS; dz <= BIOME_BLEND_RADIUS; dz++) {
						BiomeMap bm = getBlendBiome(dx, dz);
						if (bm == BiomeMap.NULL) continue;
						int rmult;
						switch (type) {
							case GRASS:
								rmult = getGrassColor(bm, colormap, x + dx, z + dz);
								break;
							case FOLIAGE:
								rmult = getFoliageColor(bm, colormap, x + dx, z + dz);
								break;
							case SWAMP:
								rmult = (bm == BiomeMap.SWAMPLAND) ? swampmap[bm.biomeLookup()] : colormap[bm.biomeLookup()];
								break;
							case WATER:
								rmult = bm.getWaterColorMult();
								break;
							default:
								rmult = colormap[bm.biomeLookup()];
								break;
						}
						raccum += (rmult >> 16) & 0xFF;
						gaccum += (rmult >> 8) & 0xFF;
						baccum += rmult & 0xFF;
						cnt++;
					}
				}
				cnt = (cnt > 0) ? cnt : 1;
				mult = ((raccum / cnt) << 16) | ((gaccum / cnt) << 8) | (baccum / cnt);
			} catch (Exception exc) {
				//Log.info("getBlendedColor() error: " + exc);
			}
			blendX = x;
			blendY = y;
			blendZ = z;
			blendType = type;
			blendMap = colormap;
			blendSwampMap = swampmap;
			blendResult = mult;
			return mult;
		}

		@Override
		public final int getSmoothGrassColorMultiplier(int[] colormap) {
			return getBlendedColor(BlendType.GRASS, colormap, null);
		}

		@Override
		public final int getSmoothFoliageColorMultiplier(int[] colormap) {
			return getBlendedColor(BlendType.FOLIAGE, colormap, null);
		}

		@Override
		public final int getSmoothColorMultiplier(int[] colormap, int[] swampmap) {
			return getBlendedColor(BlendType.SWAMP, colormap, swampmap);
		}

		@Override
		public final int getSmoothWaterColorMultiplier() {
			return getBlendedColor(BlendType.WATER, null, null);
		}

		@Override
		public final int getSmoothWaterColorMultiplier(int[] colormap) {
			return getBlendedColor(BlendType.COLORMAP, colormap, null);
		}

		/**
		 * Step current position in given direction
		 */
		@Override
		public final void stepPosition(BlockStep step) {
			blk = null;

			switch (step.ordinal()) {
			case 0:
				x++;
				bx++;

				if (bx == 16) /* Next chunk? */
				{
					bx = 0;
					chunkindex++;
					if ((chunkindex >= snapcnt) || (chunkindex < 0)) {
						snap = getEmpty();
					} else {
						snap = snaparray[chunkindex];
					}
				}

				break;

			case 1:
				y++;

				if (y >= worldheight) {
					blk = DynmapBlockState.AIR;
				}

				break;

			case 2:
				z++;
				bz++;

				if (bz == 16) /* Next chunk? */
				{
					bz = 0;
					chunkindex += x_dim;
					if ((chunkindex >= snapcnt) || (chunkindex < 0)) {
						snap = getEmpty();
					} else {
						snap = snaparray[chunkindex];
					}
				}
				break;

			case 3:
				x--;
				bx--;

				if (bx == -1) /* Next chunk? */
				{
					bx = 15;
					chunkindex--;
					if ((chunkindex >= snapcnt) || (chunkindex < 0)) {
						snap = getEmpty();
					} else {
						snap = snaparray[chunkindex];
					}
				}

				break;

			case 4:
				y--;

				if (y < ymin) {
					blk = DynmapBlockState.AIR;
				}

				break;

			case 5:
				z--;
				bz--;

				if (bz == -1) /* Next chunk? */
				{
					bz = 15;
					chunkindex -= x_dim;
					if ((chunkindex >= snapcnt) || (chunkindex < 0)) {
						snap = getEmpty();
					} else {
						snap = snaparray[chunkindex];
					}
				}
				break;
			}

			laststep = step;
		}

		/**
		 * Unstep current position to previous position
		 */
		@Override
		public final BlockStep unstepPosition() {
			BlockStep ls = laststep;
			stepPosition(unstep[ls.ordinal()]);
			return ls;
		}

		/**
		 * Unstep current position in oppisite director of given step
		 */
		@Override
		public final void unstepPosition(BlockStep s) {
			stepPosition(unstep[s.ordinal()]);
		}

		@Override
		public final void setY(int y) {
			if (y > this.y) {
				laststep = BlockStep.Y_PLUS;
			} else {
				laststep = BlockStep.Y_MINUS;
			}

			this.y = y;

			if ((y < ymin) || (y >= worldheight)) {
				blk = DynmapBlockState.AIR;
			} else {
				blk = null;
			}
		}

		@Override
		public final int getX() {
			return x;
		}

		@Override
		public final int getY() {
			return y;
		}

		@Override
		public final int getZ() {
			return z;
		}

		@Override
		public final DynmapBlockState getBlockTypeAt(BlockStep s) {
			return getBlockTypeAt(s.xoff, s.yoff, s.zoff);
		}

		@Override
		public final BlockStep getLastStep() {
			return laststep;
		}

		@Override
		public final int getWorldHeight() {
			return worldheight;
		}
		@Override
	    public final int getWorldYMin() {
			return ymin;
		}
	    /**
	     * Get world sealevel
	     */
        @Override
	    public final int getWorldSeaLevel() {
	    	return sealevel;
	    }
		@Override
		public final long getBlockKey() {
			return (((chunkindex * (worldheight - ymin)) + (y - ymin)) << 8) | (bx << 4) | bz;
		}

		@Override
		public final RenderPatchFactory getPatchFactory() {
			return HDBlockModels.getPatchDefinitionFactory();
		}

		@Override
		public final Object getBlockTileEntityField(String fieldId) {
			// TODO: handle tile entities here
			return null;
		}

		@Override
		public final DynmapBlockState getBlockTypeAt(int xoff, int yoff, int zoff) {
			int nx = x + xoff;
			int ny = y + yoff;
			int nz = z + zoff;
			int nchunkindex = ((nx >> 4) - x_min) + (((nz >> 4) - z_min) * x_dim);
			if ((nchunkindex >= snapcnt) || (nchunkindex < 0)) {
				return DynmapBlockState.AIR;
			} else {
				return snaparray[nchunkindex].getBlockType(nx & 0xF, ny, nz & 0xF);
			}
		}

		@Override
		public final Object getBlockTileEntityFieldAt(String fieldId, int xoff, int yoff, int zoff) {
			return null;
		}

		@Override
		public final long getInhabitedTicks() {
			try {
				return snap.getInhabitedTicks();
			} catch (Exception exc) {
				return 0;
			}
		}

		@Override
		public final DynmapBlockState getBlockType() {
			if (blk == null) {
				blk = snap.getBlockType(bx, y, bz);
			}
			return blk;
		}

		@Override
		public int getDataVersion() {
			return (snap != null) ? snap.dataVersion : 0;
		}

		@Override
		public String getChunkStatus() {
			return (snap != null) ? snap.chunkStatus : null;
		}
	}

	public int getGrassColor(BiomeMap bm, int[] colormap, int x, int z) {
		return bm.getModifiedGrassMultiplier(colormap[bm.biomeLookup()]);
	}

	public int getFoliageColor(BiomeMap bm, int[] colormap, int x, int z) {
		return bm.getModifiedFoliageMultiplier(colormap[bm.biomeLookup()]);
	}

	private class OurEndMapIterator extends OurMapIterator {
		OurEndMapIterator(int x0, int y0, int z0) {
			super(x0, y0, z0);
		}

		@Override
		public final int getBlockSkyLight() {
			return 15;
		}
	}

	private static final GenericChunkSection STONESECTION = (new GenericChunkSection.Builder()).singleBiome(BiomeMap.PLAINS).singleBlockState(DynmapBlockState.getBaseStateByName(DynmapBlockState.STONE_BLOCK)).build();
	private static final GenericChunkSection WATERSECTION = (new GenericChunkSection.Builder()).singleBiome(BiomeMap.OCEAN).singleBlockState(DynmapBlockState.getBaseStateByName(DynmapBlockState.WATER_BLOCK)).build();

	private final GenericChunkCache cache;

	// Lazy generic chunks (tailored to height of world)
	private GenericChunk empty_chunk;
	private GenericChunk stone_chunk;
	private GenericChunk ocean_chunk;
	
	private GenericChunk getEmpty() {
		if (empty_chunk == null) {
			empty_chunk = (new GenericChunk.Builder(dw.minY, dw.worldheight)).build();
		}
		return empty_chunk;
	}
	private GenericChunk getStone() {
		if (stone_chunk == null) {
			GenericChunk.Builder bld = new GenericChunk.Builder(dw.minY, dw.worldheight);
			for (int sy = -sectoff; sy < 4; sy++) { bld.addSection(sy, STONESECTION); }
			stone_chunk = bld.build();
		}
		return stone_chunk;		
	}
	private GenericChunk getOcean() {
		if (ocean_chunk == null) {
			GenericChunk.Builder bld = new GenericChunk.Builder(dw.minY, dw.worldheight);
			for (int sy = -sectoff; sy < 3; sy++) { bld.addSection(sy, STONESECTION); }
			bld.addSection(3, WATERSECTION);	// Put stone with ocean on top - less expensive render
			ocean_chunk = bld.build();
		}
		return ocean_chunk;		
	}
	/**
	 * Construct empty cache
	 */
	public GenericMapChunkCache(GenericChunkCache c) {
		cache = c;	// Save reference to cache		
	}

	public void setChunks(DynmapWorld dw, List<DynmapChunk> chunks) {
		this.dw = dw;
		Long zoomSeed = dw.getBiomeZoomSeed();
		useBiomeZoom = (zoomSeed != null);
		biomeZoomSeed = useBiomeZoom ? zoomSeed : 0L;
		nsect = (int)Math.ceil((dw.worldheight - dw.minY) / 16.0);
		sectoff = (int)(Math.ceil((-dw.minY) / 16.0));
		this.chunks = chunks;

		/* Compute range */
		if (chunks.isEmpty()) {
			this.x_min = 0;
			this.x_max = 0;
			this.z_min = 0;
			this.z_max = 0;
			x_dim = 1;
		}
		else {
			x_min = x_max = chunks.get(0).x;
			z_min = z_max = chunks.get(0).z;

			for (DynmapChunk c : chunks) {
				if (c.x > x_max) {
					x_max = c.x;
				}

				if (c.x < x_min) {
					x_min = c.x;
				}

				if (c.z > z_max) {
					z_max = c.z;
				}

				if (c.z < z_min) {
					z_min = c.z;
				}
			}

			x_dim = x_max - x_min + 1;
		}

		snapcnt = x_dim * (z_max - z_min + 1);
		snaparray = new GenericChunk[snapcnt];
		isSectionNotEmpty = new boolean[snapcnt][];

	}

	private boolean isChunkVisible(DynmapChunk chunk) {
		boolean vis = true;
		if (visible_limits != null) {
			vis = false;
			for (VisibilityLimit limit : visible_limits) {
				if (limit.doIntersectChunk(chunk.x, chunk.z)) {
					vis = true;
					break;
				}
			}
		}
		if (vis && (hidden_limits != null)) {
			for (VisibilityLimit limit : hidden_limits) {
				if (limit.doIntersectChunk(chunk.x, chunk.z)) {
					vis = false;
					break;
				}
			}
		}
		return vis;
	}

	private boolean tryChunkCache(DynmapChunk chunk, boolean vis) {
		/* Check if cached chunk snapshot found */
		GenericChunk ss;
		ChunkCacheRec ssr = cache.getSnapshot(dw.getName(), chunk.x, chunk.z);
		if (ssr != null) {
			ss = ssr.ss;
			if (!vis) {
				if (null == hidestyle) {
					ss = getEmpty();
				} 
				else {
					switch (hidestyle) {
						case FILL_STONE_PLAIN:
							ss = getStone();
							break;
						case FILL_OCEAN:
							ss = getOcean();
							break;
						default:
							ss = getEmpty();
							break;
					}
				}
			}
			int idx = (chunk.x - x_min) + (chunk.z - z_min) * x_dim;
			snaparray[idx] = ss;
		}
		return (ssr != null);
	}

	// Prep snapshot and add to cache
	private void prepChunkSnapshot(DynmapChunk chunk, GenericChunk ss) {
		DynIntHashMap tileData = new DynIntHashMap();

		ChunkCacheRec ssr = new ChunkCacheRec();
		ssr.ss = ss;
		ssr.tileData = tileData;
		
		cache.putSnapshot(dw.getName(), chunk.x, chunk.z, ssr);
	}

	// Load generic chunk from existing and already loaded chunk
	protected abstract GenericChunk getLoadedChunk(DynmapChunk ch);
	// Load generic chunk from unloaded chunk
	protected abstract GenericChunk loadChunk(DynmapChunk ch);
	// Load generic chunk from existing and already loaded chunk async
	protected Supplier<GenericChunk> getLoadedChunkAsync(DynmapChunk ch) {
		throw new IllegalStateException("Not implemeted");
	}
	// Load generic chunks from unloaded chunk async
	protected Supplier<GenericChunk> loadChunkAsync(DynmapChunk ch){
		throw new IllegalStateException("Not implemeted");
	}
	
	/**
	 * Read NBT data from loaded chunks - needs to be called from server/world
	 * thread to be safe
	 * 
	 * @returns number loaded
	 */
	public int getLoadedChunks() {
		int cnt = 0;
		if (!dw.isLoaded()) {
			isempty = true;
			unloadChunks();
			return 0;
		}
		ListIterator<DynmapChunk> iter = chunks.listIterator();
		while (iter.hasNext()) {
			long startTime = System.nanoTime();
			DynmapChunk chunk = iter.next();
			int chunkindex = (chunk.x - x_min) + (chunk.z - z_min) * x_dim;
			if (snaparray[chunkindex] != null)
				continue; // Skip if already processed

			boolean vis = isChunkVisible(chunk);

			/* Check if cached chunk snapshot found */
			if (tryChunkCache(chunk, vis)) {
				endChunkLoad(startTime, ChunkStats.CACHED_SNAPSHOT_HIT);
				cnt++;
			}
			// If chunk is loaded and not being unloaded, we're grabbing its NBT data
			else {
				// Get generic chunk from already loaded chunk, if we can
				GenericChunk ss = getLoadedChunk(chunk);
				if (ss != null) {
					if (vis) { // If visible
						prepChunkSnapshot(chunk, ss);
					}
					else {
						if (null == hidestyle) {
							ss = getEmpty();
						}
						else {
							switch (hidestyle) {
								case FILL_STONE_PLAIN:
									ss = getStone();
									break;
								case FILL_OCEAN:
									ss = getOcean();
									break;
								default:
									ss = getEmpty();
									break;
							}
						}
					}
					snaparray[chunkindex] = ss;
					endChunkLoad(startTime, ChunkStats.LOADED_CHUNKS);
					cnt++;
				}
			}
		}
		return cnt;
	}

	/**
	 * Read NBT data from loaded chunks - do not needs to be called from server/world <p>
	 * Will throw {@link IllegalStateException} if not supporting
	 */
	public void getLoadedChunksAsync() {
		class SimplePair { //simple pair of the supplier that finishes read async, and a consumer that also finish his work async
			final Supplier<GenericChunk> supplier;
			final BiConsumer<GenericChunk, Long> consumer;

			SimplePair(Supplier<GenericChunk> supplier, BiConsumer<GenericChunk, Long> consumer) {
				this.supplier = supplier;
				this.consumer = consumer;
			}
		}
		if (!dw.isLoaded()) {
			isempty = true;
			unloadChunks();
			return;
		}
		List<SimplePair> lastApply = new ArrayList<>();
		for (DynmapChunk dynmapChunk : chunks) {
			long startTime = System.nanoTime();
			int chunkIndex = (dynmapChunk.x - x_min) + (dynmapChunk.z - z_min) * x_dim;
			if (snaparray[chunkIndex] != null)
				continue; // Skip if already processed

			boolean vis = isChunkVisible(dynmapChunk);

			/* Check if cached chunk snapshot found */
			if (tryChunkCache(dynmapChunk, vis)) {
				endChunkLoad(startTime, ChunkStats.CACHED_SNAPSHOT_HIT);
			}
			// If chunk is loaded and not being unloaded, we're grabbing its NBT data
			else {
				// Get generic chunk from already loaded chunk, if we can
				Supplier<GenericChunk> supplier = getLoadedChunkAsync(dynmapChunk);
				long startPause = System.nanoTime();
				BiConsumer<GenericChunk, Long> consumer = (ss, reloadTime) -> {
					if (ss == null) return;
					long pause = reloadTime - startPause;
					if (vis) { // If visible
						prepChunkSnapshot(dynmapChunk, ss);
					} else {
						if (null == hidestyle) {
							ss = getEmpty();
						} else {
							switch (hidestyle) {
								case FILL_STONE_PLAIN:
									ss = getStone();
									break;
								case FILL_OCEAN:
									ss = getOcean();
									break;
								default:
									ss = getEmpty();
									break;
							}
						}
					}
					snaparray[chunkIndex] = ss;
					endChunkLoad(startTime - pause, ChunkStats.LOADED_CHUNKS);

				};
				lastApply.add(new SimplePair(supplier, consumer));
			}
		}
		//impact on the main thread should be minimal, so we plan and finish the work after main thread finished it's part
		lastApply.forEach(simplePair -> {
			long reloadWork = System.nanoTime();
			simplePair.consumer.accept(simplePair.supplier.get(), reloadWork);
		});
	}

	@Override
	public int loadChunks(int max_to_load) {
		return getLoadedChunks() + readChunks(max_to_load);
	}

	/**
	 * Loads all chunks in the world asynchronously.
	 * <p>
	 * If it is not supported, it will throw {@link IllegalStateException}
	 */
	public void loadChunksAsync() {
		getLoadedChunksAsync();
		readChunksAsync();
	}

	public int readChunks(int max_to_load) {
		if (!dw.isLoaded()) {
			isempty = true;
			unloadChunks();
			return 0;
		}

		int cnt = 0;

		if (iterator == null) {
			iterator = chunks.listIterator();
		}

		DynmapCore.setIgnoreChunkLoads(true);

		// Load the required chunks.
		while ((cnt < max_to_load) && iterator.hasNext()) {
			long startTime = System.nanoTime();

			DynmapChunk chunk = iterator.next();

			int chunkindex = (chunk.x - x_min) + (chunk.z - z_min) * x_dim;

			if (snaparray[chunkindex] != null)
				continue; // Skip if already processed

			boolean vis = isChunkVisible(chunk);

			/* Check if cached chunk snapshot found */
			if (tryChunkCache(chunk, vis)) {
				endChunkLoad(startTime, ChunkStats.CACHED_SNAPSHOT_HIT);
			}
			else {
				GenericChunk ss = loadChunk(chunk);
				// If read was good
				if (ss != null) {
					// If hidden
					if (!vis) {
						if (null == hidestyle) {
							ss = getEmpty();
						}
						else {
							switch (hidestyle) {
								case FILL_STONE_PLAIN:
									ss = getStone();
									break;
								case FILL_OCEAN:
									ss = getOcean();
									break;
								default:
									ss = getEmpty();
									break;
							}
						}
					}
					else {
						// Prep snapshot
						prepChunkSnapshot(chunk, ss);
					}
					snaparray[chunkindex] = ss;
					endChunkLoad(startTime, ChunkStats.UNLOADED_CHUNKS);
				}
				else {
					endChunkLoad(startTime, ChunkStats.UNGENERATED_CHUNKS);
				}
			}
			cnt++;
		}

		DynmapCore.setIgnoreChunkLoads(false);

		if (iterator.hasNext() == false) { /* If we're done */
			isempty = true;

			/* Fill missing chunks with empty dummy chunk */
			for (int i = 0; i < snaparray.length; i++) {
				if (snaparray[i] == null) {
					snaparray[i] = getEmpty();
				}
				else if (!snaparray[i].isEmpty) {
					isempty = false;
				}
			}
		}
		return cnt;
	}

	/**
	 * It loads chunks from the cache or from the world, and if the chunk is not visible, it fills it with stone, ocean or
	 * empty chunk
	 * <p>
	 * if it's not supported, will throw {@link IllegalStateException}
	 */
	public void readChunksAsync() {
		class SimplePair { //pair of the chunk and the data which is readed async
			private final Supplier<GenericChunk> supplier;
			private final DynmapChunk chunk;

			SimplePair(DynmapChunk chunk) {
				this.chunk = chunk;
				this.supplier = loadChunkAsync(chunk);
			}
		}
		if (!dw.isLoaded()) {
			isempty = true;
			unloadChunks();
			return;
		}

		List<DynmapChunk> chunkList;
		if (iterator == null) {
			iterator = Collections.emptyListIterator();
			chunkList = new ArrayList<>(this.chunks);
		} else {
			chunkList = new ArrayList<>();
			iterator.forEachRemaining(chunkList::add);
		}
		//if before increent was 0, means that we are the first, so we need to set this
		if (loadingChunks.getAndIncrement() == 0) {
			DynmapCore.setIgnoreChunkLoads(true);
		}

		try {
			List<DynmapChunk> cached = new ArrayList<>();
			List<SimplePair> notCached = new ArrayList<>();

			iterator.forEachRemaining(chunkList::add);
			chunkList.stream()
					.filter(chunk -> snaparray[(chunk.x - x_min) + (chunk.z - z_min) * x_dim] == null)
					.forEach(chunk -> {
						if (cache.getSnapshot(dw.getName(), chunk.x, chunk.z) == null) {
							notCached.add(new SimplePair(chunk));
						} else {
							cached.add(chunk);
						}
					});

			cached.forEach(chunk -> {
				long startTime = System.nanoTime();
				tryChunkCache(chunk, isChunkVisible(chunk));
				endChunkLoad(startTime, ChunkStats.CACHED_SNAPSHOT_HIT);
			});
			notCached.forEach(chunkSupplier -> {
				long startTime = System.nanoTime();
				GenericChunk chunk = chunkSupplier.supplier.get();
				DynmapChunk dynmapChunk = chunkSupplier.chunk;
				if (chunk != null) {
					// If hidden
					if (isChunkVisible(dynmapChunk)) {
						// Prep snapshot
						prepChunkSnapshot(dynmapChunk, chunk);
					} else {
						if (null == hidestyle) {
							chunk = getEmpty();
						} else {
							switch (hidestyle) {
								case FILL_STONE_PLAIN:
									chunk = getStone();
									break;
								case FILL_OCEAN:
									chunk = getOcean();
									break;
								default:
									chunk = getEmpty();
									break;
							}
						}
					}
					snaparray[(dynmapChunk.x - x_min) + (dynmapChunk.z - z_min) * x_dim] = chunk;
					endChunkLoad(startTime, ChunkStats.UNLOADED_CHUNKS);
				} else {
					endChunkLoad(startTime, ChunkStats.UNGENERATED_CHUNKS);
				}
			});

			isempty = true;
			/* Fill missing chunks with empty dummy chunk */
			for (int i = 0; i < snaparray.length; i++) {
				if (snaparray[i] == null) {
					snaparray[i] = getEmpty();
				} else if (!snaparray[i].isEmpty) {
					isempty = false;
				}
			}
		} finally {
			if (loadingChunks.decrementAndGet() == 0) {
				DynmapCore.setIgnoreChunkLoads(false);
			}
		}
	}

	/**
	 * Test if done loading
	 */
	@Override
	public boolean isDoneLoading() {
		if (!dw.isLoaded()) {
			return true;
		}
		if (iterator != null) {
			return !iterator.hasNext();
		}

		return false;
	}

	/**
	 * Test if all empty blocks
	 */
	@Override
	public boolean isEmpty() {
		return isempty;
	}

	/**
	 * Unload chunks
	 */
	@Override
	public void unloadChunks() {
		if (snaparray != null) {
			for (int i = 0; i < snaparray.length; i++) {
				snaparray[i] = null;
			}

			snaparray = null;
		}
	}

	private void initSectionData(int idx) {
		isSectionNotEmpty[idx] = new boolean[nsect + 1];

		if (!snaparray[idx].isEmpty) {
			for (int i = 0; i < nsect; i++) {
				if (snaparray[idx].isSectionEmpty(i - sectoff) == false) {
					isSectionNotEmpty[idx][i] = true;
				}
			}
		}
	}

	@Override
    public boolean isEmptySection(int sx, int sy, int sz) {
        int idx = (sx - x_min) + (sz - z_min) * x_dim;
    	boolean[] flags = isSectionNotEmpty[idx];
        if(flags == null) {
            initSectionData(idx);
            flags = isSectionNotEmpty[idx];
        }
        return !flags[sy + sectoff];
    }

	/**
	 * Get cache iterator
	 */
	@Override
	public MapIterator getIterator(int x, int y, int z) {
		if (dw.getEnvironment().equals("the_end")) {
			return new OurEndMapIterator(x, y, z);
		}
		return new OurMapIterator(x, y, z);
	}

	/**
	 * Set hidden chunk style (default is FILL_AIR)
	 */
	@Override
	public void setHiddenFillStyle(HiddenChunkStyle style) {
		this.hidestyle = style;
	}

	/**
	 * Add visible area limit - can be called more than once Needs to be set before
	 * chunks are loaded Coordinates are block coordinates
	 */
	@Override
	public void setVisibleRange(VisibilityLimit lim) {
		if (visible_limits == null)
			visible_limits = new ArrayList<>();
		visible_limits.add(lim);
	}

	/**
	 * Add hidden area limit - can be called more than once Needs to be set before
	 * chunks are loaded Coordinates are block coordinates
	 */
	@Override
	public void setHiddenRange(VisibilityLimit lim) {
		if (hidden_limits == null)
			hidden_limits = new ArrayList<>();
		hidden_limits.add(lim);
	}

	@Override
	public DynmapWorld getWorld() {
		return dw;
	}
	
	@Override
    public boolean setChunkDataTypes(boolean blockdata, boolean biome, boolean highestblocky, boolean rawbiome) {
		return true;
	}

	// Data version of 26.4-snapshot-1, the first to store biomes per block
	private static final int DATA_VERSION_BIOMES_PER_BLOCK = 5119;

	private static final String litStates[] = { "light", "spawn", "heightmaps", "full", "minecraft:light", "minecraft:spawn", "minecraft:heightmaps", "minecraft:full"};

	/**
	 * Resolve a block state from its palette name and property string ("prop=value,prop=value", may be empty).
	 * <p>
	 * Default implementation matches against the registered DynmapBlockState names. Without properties it returns
	 * the block's base (first registered) state, which is wrong for 26.3+ chunks: there, an entry without
	 * properties means the block's <em>default</em> state, which only the game knows. Platforms should override
	 * this to resolve through the game's block registry.
	 */
	protected DynmapBlockState lookupBlockState(String name, String statestr) {
		DynmapBlockState bs = null;
		if ((statestr != null) && (!statestr.isEmpty())) {
			bs = DynmapBlockState.getStateByNameAndState(name, statestr);
		}
		if (bs == null) {
			bs = DynmapBlockState.getBaseStateByName(name);
		}
		return bs;
	}

	/**
	 * Resolve one entry of a section block state palette ("block_states" / "palette", 1.18+).
	 * Entry formats seen so far:
	 * <ul>
	 *   <li>1.18 - 26.2: compound { Name: "ns:block", Properties: { prop: "value", ... } }</li>
	 *   <li>26.3+: plain string "ns:block" (list of strings when no entry has properties)</li>
	 *   <li>26.3+: compound { "": "ns:block" } for entries without properties</li>
	 *   <li>26.3+: compound { id: "ns:block", properties: { prop: "value", ... } }</li>
	 * </ul>
	 * In the 26.3+ codec an entry without properties denotes the block's default state; otherwise all
	 * properties are listed.
	 */
	private DynmapBlockState parseBlockStatePaletteEntry(GenericNBTList plist, int pi) {
		String pname = null;
		String statestr = null;
		String s = plist.getString(pi);
		// String entry (26.3+); older platform NBT wrappers may return SNBT of a compound here, so skip those
		if ((s != null) && (!s.isEmpty()) && (s.charAt(0) != '{')) {
			int bracket = s.indexOf('[');
			if (bracket >= 0) {	// Defensive: "ns:block[prop=value,...]"
				int end = s.lastIndexOf(']');
				pname = s.substring(0, bracket);
				statestr = s.substring(bracket + 1, (end > bracket) ? end : s.length());
			}
			else {
				pname = s;
			}
		}
		else {
			GenericNBTCompound tc = plist.getCompound(pi);
			String propkey = "Properties";
			pname = tc.getString("Name");
			if ((pname == null) || pname.isEmpty()) {	// 26.3+ compound forms
				propkey = "properties";
				pname = tc.getString("id");
				if ((pname == null) || pname.isEmpty()) {
					pname = tc.getString("");
				}
			}
			if (tc.contains(propkey)) {
				StringBuilder sb = new StringBuilder();
				GenericNBTCompound prop = tc.getCompound(propkey);
				for (String pid : prop.getAllKeys()) {
					if (sb.length() > 0) sb.append(',');
					sb.append(pid).append('=').append(prop.getAsString(pid));
				}
				statestr = sb.toString();
			}
		}
		DynmapBlockState bs = null;
		if ((pname != null) && (!pname.isEmpty())) {
			bs = lookupBlockState(pname, statestr);
		}
		return (bs != null) ? bs : DynmapBlockState.AIR;
	}

	public GenericChunk parseChunkFromNBT(GenericNBTCompound orignbt) {
		GenericNBTCompound nbt = orignbt;
		if ((nbt != null) && nbt.contains("Level", GenericNBTCompound.TAG_COMPOUND)) {
			nbt = nbt.getCompound("Level");
		}
		if (nbt == null) return null;
		// Renamed from "Status" to "status" in 26.4
		String status = nbt.contains("status") ? nbt.getString("status") : nbt.getString("Status");
		int version = orignbt.getInt("DataVersion");
		boolean lit = nbt.getBoolean("isLightOn") || orignbt.contains("starlight.light_version"); // Chunks with Starlight data always have isLightOn as false. Affects chunks from Paper and Fabric servers with the Starlight mod.
		boolean hasLitState = false;
		if (status != null) {
			for (String litState : litStates) {
				if (status.equals(litState)) {
					hasLitState = true;
				}
			}
		}
		boolean hasLight = false; // pessimistic: only has light if we see it, due to WB and other flawed chunk generation hasLitState;	// Assume good light in a lit state
		
		// Start generic chunk builder
		GenericChunk.Builder bld = new GenericChunk.Builder(dw.minY,  dw.worldheight);
		int x = nbt.getInt("xPos");
		int z = nbt.getInt("zPos");

		// Set chunk info
		bld.coords(x, z).chunkStatus(status).dataVersion(version);
		// Biomes are stored per block since 26.4-snapshot-1. A section with a single biome does not show it,
		// so also go by the data version.
		boolean biomesPerBlock = (version >= DATA_VERSION_BIOMES_PER_BLOCK);
		
        if (nbt.contains("InhabitedTime")) {
        	bld.inhabitedTicks(nbt.getLong("InhabitedTime"));
        }
        // Check for 2D or old 3D biome data from chunk level: need these when we build old sections
        List<BiomeMap[]> old3d = null;	// By section, then YZX list
        BiomeMap[] old2d = null;
        if (nbt.contains("Biomes")) {
            int[] bb = nbt.getIntArray("Biomes");
        	if (bb != null) {
        		// If v1.15+ format
        		if (bb.length > 256) {
        			old3d = new ArrayList<>();
        			// Get 4 x 4 x 4 list for each section
        			for (int sect = 0; sect < (bb.length / 64); sect++) {
        				BiomeMap smap[] = new BiomeMap[64];
        				for (int i = 0; i < 64; i++) {
        					smap[i] = BiomeMap.byBiomeID(bb[sect*64 + i]);
        				}
        				old3d.add(smap);
        			}
        	    }
        	    else { // Else, older chunks
        	    	old2d = new BiomeMap[256];
        	        for (int i = 0; i < bb.length; i++) {
    					old2d[i] = BiomeMap.byBiomeID(bb[i]);
        	        }
        	    }
            }
        }
        // Start section builder
        GenericChunkSection.Builder sbld = new GenericChunkSection.Builder();
        /* Get sections */
        GenericNBTList sect = nbt.contains("sections") ? nbt.getList("sections", 10) : nbt.getList("Sections", 10);
        // And process sections
        for (int i = 0; i < sect.size(); i++) {
            GenericNBTCompound sec = sect.getCompound(i);
            int secnum = sec.getByte("Y");
            
            DynmapBlockState[] palette;
            // If we've got palette and block states list, process non-empty section
            if (sec.contains("Palette", 9) && sec.contains("BlockStates", 12)) {
                GenericNBTList plist = sec.getList("Palette", 10);
                long[] statelist = sec.getLongArray("BlockStates");
                palette = new DynmapBlockState[plist.size()];
                for (int pi = 0; pi < plist.size(); pi++) {
                    GenericNBTCompound tc = plist.getCompound(pi);
                    String pname = tc.getString("Name");
                    if (tc.contains("Properties")) {
                        StringBuilder statestr = new StringBuilder();
                        GenericNBTCompound prop = tc.getCompound("Properties");
                        for (String pid : prop.getAllKeys()) {
                            if (statestr.length() > 0) statestr.append(',');
                            statestr.append(pid).append('=').append(prop.getAsString(pid));
                        }
                        palette[pi] = DynmapBlockState.getStateByNameAndState(pname, statestr.toString());
                    }
                    if (palette[pi] == null) {
                        palette[pi] = DynmapBlockState.getBaseStateByName(pname);
                    }
                    if (palette[pi] == null) {
                        palette[pi] = DynmapBlockState.AIR;
                    }
                }
            	int recsperblock = (4096 + statelist.length - 1) / statelist.length;
            	int bitsperblock = 64 / recsperblock;
            	GenericBitStorage db = null;
            	DataBitsPacked dbp = null;
				DynmapBlockState lastState = null;
				int lastIndex = -1;
            	try {
            		db = nbt.makeBitStorage(bitsperblock, 4096, statelist);
            	} catch (Exception ex) {	// Handle legacy encoded
	            	bitsperblock = (statelist.length * 64) / 4096;
            		dbp = new DataBitsPacked(bitsperblock, 4096, statelist);
            	}
                if (bitsperblock > 8) {	// Not palette
					if (dbp != null) {
						// Loop through section (yzx order)
						for (int j = 0; j < 4096; j++) {
							int v = dbp.getAt(j);
							if (v != lastIndex) {
								lastState = DynmapBlockState.getStateByGlobalIndex(v);
								lastIndex = v;
							}
							sbld.xyzBlockState(j, lastState);
						}
					}
					else if (db != null) {
						// Loop through section (yzx order)
						for (int j = 0; j < 4096; j++) {
	                    	int v = db.get(j);
							if (v != lastIndex) {
								lastState = DynmapBlockState.getStateByGlobalIndex(v);
								lastIndex = v;
							}
    	                	sbld.xyzBlockState(j, lastState);
        	            }
					}
                }
                else {
    				sbld.xyzBlockStatePalette(palette);	// Set palette
					if (db != null) {
						// Loop through section (yzx order)
						for (int j = 0; j < 4096; j++) {
	    					int v = db.get(j);
    	                	sbld.xyzBlockStateInPalette(j, (short)v);
    					}
					}
					else if (dbp != null) {
						// Loop through section (yzx order)
	    				for (int j = 0; j < 4096; j++) {
    						int v = dbp.getAt(j);
        	            	sbld.xyzBlockStateInPalette(j, (short)v);
    					}
					}
                }
            }
            else if (sec.contains("block_states", GenericNBTCompound.TAG_COMPOUND)) {	// 1.18
            	GenericNBTCompound block_states = sec.getCompound("block_states");
            	// If we've got palette, process non-empty section
            	if (block_states.contains("palette", GenericNBTCompound.TAG_LIST)) {
            		long[] statelist = block_states.contains("data", GenericNBTCompound.TAG_LONG_ARRAY) ? block_states.getLongArray("data") : new long[4096 / 64]; // Handle zero bit palette (all same)
            		GenericNBTList plist = block_states.getList("palette", GenericNBTCompound.TAG_COMPOUND);
            		palette = new DynmapBlockState[plist.size()];
            		for (int pi = 0; pi < plist.size(); pi++) {
            			palette[pi] = parseBlockStatePaletteEntry(plist, pi);
            		}
        			GenericBitStorage db = null;
        			DataBitsPacked dbp = null;

        			int bitsperblock = (statelist.length * 64) / 4096;
        			int expectedStatelistLength = (4096 + (64 / bitsperblock) - 1) / (64 / bitsperblock);
        			if (statelist.length == expectedStatelistLength) {
        				db = nbt.makeBitStorage(bitsperblock, 4096, statelist);
        			}
        			else {
		            	bitsperblock = (statelist.length * 64) / 4096;
	            		dbp = new DataBitsPacked(bitsperblock, 4096, statelist);
        			}
					sbld.xyzBlockStatePalette(palette);	// Set palette
					if (db != null) {
						// Loop through section (yzx order)
						for (int j = 0; j < 4096; j++) {
							int v = db.get(j);
							sbld.xyzBlockStateInPalette(j, (short)v);
						}
					}
					else if (dbp != null) {
						// Loop through section (yzx order)
						for (int j = 0; j < 4096; j++) {
							int v = dbp.getAt(j);
							sbld.xyzBlockStateInPalette(j, (short)v);
						}
					}
            	}
            }
            if (sec.contains("BlockLight")) {
            	sbld.emittedLight(sec.getByteArray("BlockLight"));
            }
            if (sec.contains("SkyLight")) {
            	sbld.skyLight(sec.getByteArray("SkyLight"));
            	hasLight = true;
            }
			// If section biome palette
			if (sec.contains("biomes")) {
                GenericNBTCompound nbtbiomes = sec.getCompound("biomes");
                long[] bdataPacked = nbtbiomes.getLongArray("data");
                GenericNBTList bpalette = nbtbiomes.getList("palette", 8);
                GenericBitStorage bdata = null;
                // Up to 26.3 a section has one biome per 4x4x4 cell (64 entries), which never needs 64 longs.
                // 26.4 stores one per block (4096 entries, 64 longs or more), written with
                // ceil(log2(palette size)) bits per entry. These are kept packed and read per block.
                if (bdataPacked.length >= 64) {
                    BiomeMap[] bpal = new BiomeMap[bpalette.size()];
                    for (int j = 0; j < bpal.length; j++) {
                        bpal[j] = BiomeMap.byBiomeResourceLocation(bpalette.getString(j));
                    }
                    bdata = nbt.makeBitStorage(Math.max(1, 32 - Integer.numberOfLeadingZeros(bpal.length - 1)), 4096, bdataPacked);
                    sbld.packedBiomes(bpal, bdata);
                    biomesPerBlock = true;
                }
                else {
                    if (bdataPacked.length > 0) {
                        int valsPerLong = (64 / bdataPacked.length);
                        bdata = nbt.makeBitStorage((64 + valsPerLong - 1) / valsPerLong, 64, bdataPacked);
                    }
                    for (int j = 0; j < 64; j++) {
                        int b = bdata != null ? bdata.get(j) : 0;
                        sbld.xyzBiome(j & 0x3, (j & 0x30) >> 4, (j & 0xC) >> 2, BiomeMap.byBiomeResourceLocation(bpalette.getString(b)));
                    }
                }
            }
			else {	// Else, apply legacy biomes
				if (old3d != null) {
					BiomeMap m[] = old3d.get((secnum > 0) ? ((secnum < old3d.size()) ? secnum : old3d.size()-1) : 0);
					if (m != null) {
		                for (int j = 0; j < 64; j++) {
		                    sbld.xyzBiome(j & 0x3, (j & 0x30) >> 4, (j & 0xC) >> 2, m[j]);
		                }
					}
				}
				else if (old2d != null) {
	                for (int j = 0; j < 256; j++) {
	                    sbld.xzBiome(j & 0xF, (j & 0xF0) >> 4, old2d[j]);
	                }					
				}
			}
			// Finish and add section
			bld.addSection(secnum, sbld.build());
			sbld.reset();
        }
        // Assume skylight is only trustworthy in a lit state
		if ((!hasLitState) || (!lit)) {
			hasLight = false;
		}
        // If no light, do simple generate
        if (!hasLight) {
        	//Log.info(String.format("generateSky(%d,%d)", x, z));
        	bld.generateSky();
        }
		bld.biomesPerBlock(biomesPerBlock);
		return bld.build();
	}

}
