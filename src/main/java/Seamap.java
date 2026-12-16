import com.onthegomap.planetiler.FeatureCollector;
import com.onthegomap.planetiler.Planetiler;
import com.onthegomap.planetiler.Profile;
import com.onthegomap.planetiler.VectorTile;
import com.onthegomap.planetiler.config.Arguments;
import com.onthegomap.planetiler.geo.GeometryException;
import com.onthegomap.planetiler.geo.GeometryType;
import com.onthegomap.planetiler.geo.TileCoord;
import com.onthegomap.planetiler.reader.SourceFeature;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import com.onthegomap.planetiler.reader.osm.OsmSourceFeature;
import java.nio.file.Path;
import java.util.*;
import org.locationtech.jts.algorithm.Area;
import org.locationtech.jts.geom.*;

/**
 * Planetiler profile for the nautical chart. Emits the seamark, light, land, water, sea_area,
 * wetland and waterway layers; {@link Seamark#extractSeamarkAttributes} owns the OSM tag mapping,
 * including the derivations that invent a seamark type from plain tags (leisure=marina,
 * route=ferry, ...).
 *
 * <p>Harbours and lights additionally emit a label point, so their name still places once the
 * polygon itself is too small to hold one. An outlined landmark emits only that point.
 */
public class Seamap implements Profile {

  private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(Seamap.class);

  /** The archive's top zoom, which clients overzoom past: land keeps every ring there. */
  private final int maxzoom;

  public Seamap(int maxzoom) {
    this.maxzoom = maxzoom;
  }

  public Seamap() {
    this(com.onthegomap.planetiler.config.PlanetilerConfig.defaults().maxzoom());
  }

  /** Seamark types that stay linear even when mapped as a closed way. */
  private static final Set<String> ALWAYS_LINEAR =
      Set.of(
          "cable_overhead",
          "cable_submarine",
          "ferry_route",
          "navigation_line",
          "pipeline_overhead",
          "pipeline_submarine",
          "recommended_track",
          "separation_boundary",
          "separation_lane",
          "separation_line");

  /** Cell size for the per-family numbering, in tile pixels — a tile is 256 across. */
  private static final int CELL_PIXELS = 32;

  /** A light node this close to a structure node on the ground stands on it. */
  private static final double COLOCATED_KM = 0.02;

  /**
   * Storage backstop: the most of one family kept in a cell, whatever the tile holds. This is not
   * the selection mechanism — the style's per-family budgets in `style/layers/visibility.ts` decide
   * what draws, and this only has to stay comfortably above the largest of them so retuning them
   * never needs a planet build. Raising it costs tile bytes; lowering it below a style budget
   * silently caps that budget.
   */
  private static int cellCap(int zoom) {
    if (zoom >= 13) return Integer.MAX_VALUE;
    return zoom >= 11 ? 16 : 8;
  }

  /** The named-water-body category, or null if the feature is not one. */
  private static String seaAreaCategory(Map<String, Object> tags) {
    String natural = (String) tags.get("natural");
    if ("bay".equals(natural) || "strait".equals(natural)) return natural;
    String place = (String) tags.get("place");
    return "sea".equals(place) || "ocean".equals(place) ? place : null;
  }

  /** A water body holds its name once it is this many pixels across. */
  private static final double LABEL_SPAN_PIXELS = 40;

  private static final double EARTH_CIRCUMFERENCE_KM = 40_075.017;

  /** The zoom at which a body of this area reaches {@link #LABEL_SPAN_PIXELS}. */
  private static int labelMinZoom(double areaKm2) {
    double spanKm = Math.sqrt(areaKm2);
    double zoom =
        Math.log(LABEL_SPAN_PIXELS * EARTH_CIRCUMFERENCE_KM / (256 * spanKm)) / Math.log(2);
    return Math.clamp((int) Math.ceil(zoom), 0, 14);
  }

  /**
   * Nodes, ways and relations share one id space, so tag the element type into the high bits.
   * Without it node 123 and way 123 are the same feature to anything reading feature ids.
   * Convention from https://github.com/protomaps/basemaps (feature/FeatureId.java).
   */
  private static long featureId(SourceFeature sf) {
    if (sf instanceof OsmSourceFeature osm) {
      OsmElement element = osm.originalElement();
      long elementType =
          element instanceof OsmElement.Relation ? 3 : element instanceof OsmElement.Way ? 2 : 1;
      return (elementType << 44) | element.id();
    }
    return sf.id();
  }

  public static void main(String[] args) throws Exception {
    var arguments = Arguments.fromArgsOrConfigFile(args).withDefault("download", true);
    String area = arguments.getString("area", "geofabrik area to download", "monaco");
    Path dataDir = Path.of("data");

    // Initialize depth calculator only if --depth parameter is provided
    String depthPath =
        arguments.getString(
            "depth",
            "depth DEM: path to a Terrarium PMTiles file, or a {z}/{x}/{y} tile URL template",
            null);
    if (depthPath != null) {
      System.out.println("Loading depth data from: " + depthPath);
      Seamark.depthCalculator =
          depthPath.startsWith("http")
              ? new DepthCalculator(depthPath, 512)
              : new DepthCalculator(Path.of(depthPath));
      System.out.println("Depth data loaded successfully");
    }

    Planetiler planetiler = Planetiler.create(arguments);
    planetiler
        .setProfile(new Seamap(planetiler.config().maxzoom()))
        .addOsmSource("osm", dataDir.resolve(area + ".osm.pbf"), "geofabrik:" + area)
        .addShapefileSource("land", LandPolygons.ensureLandPolygons(dataDir))
        .overwriteOutput(dataDir.resolve("seamarks.pmtiles"))
        .run();
  }

  @Override
  public String name() {
    return "seamap";
  }

  // Baked into the archive metadata for direct .pmtiles consumers. Byte-identical
  // to the Worker's ATTRIBUTION (worker/src/index.ts) — matching bytes are what
  // let MapLibre's attribution control dedupe across sources.
  @Override
  public String attribution() {
    return "© <a href=\"https://openwaters.io/charts/seamap\">Open Waters: Seamap</a> "
        + "© <a href=\"https://www.openstreetmap.org/copyright\">OpenStreetMap</a> contributors";
  }

  /**
   * Planetiler logs a per-feature exception and moves on, which turns a systematic bug into hours
   * of silent data loss followed by an automatic publish — an uncategorized harbour once NPE'd its
   * way out of an entire planet build feature by feature. The tolerance is zero on evidence, not
   * principle: five consecutive production planet builds threw on nothing at all, so anything
   * escaping here is a bug, and an Error — which planetiler's per-feature catch (Exception) does
   * not swallow — fails the build at the first one instead of after the millionth.
   */
  @Override
  public void processFeature(SourceFeature sf, FeatureCollector features) {
    try {
      doProcessFeature(sf, features);
    } catch (RuntimeException e) {
      throw new AssertionError(
          "feature processing threw on " + sf.id() + " — failing the build", e);
    }
  }

  private void doProcessFeature(SourceFeature sf, FeatureCollector features) {
    // Process land polygons from shapefile
    if (!sf.isPoint() && "land".equals(sf.getSource())) {
      LandPolygons.processLandFeature(sf, features);
      return;
    }

    // Extract large water bodies (lakes, reservoirs) from OSM
    if ("osm".equals(sf.getSource()) && !sf.isPoint()) {
      var tags = sf.tags();
      String natural = (String) tags.get("natural");
      String water = (String) tags.get("water");

      // The land polygons carry only areas. The coastline itself is charted as its own
      // original OSM way, because deriving a line from the unioned tile polygons would
      // also draw inland water holes and clipped tile edges.
      if ("coastline".equals(natural) && sf.canBeLine()) {
        features.line("land").setMinZoom(0).setBufferPixels(LandPolygons.BUFFER_PIXELS);
      }

      if ("water".equals(natural) && sf.canBePolygon()) {
        // Kept for names/type only — rendering water is Seascape's job, and
        // every water polygon is cut out of land in postProcessTileFeatures.
        FeatureCollector.Feature waterFeature = features.polygon("water");
        // Only set type if it's not "unknown"
        if (water != null) {
          waterFeature.setAttr("water", water);
        }
        if (tags.containsKey("name")) {
          waterFeature.setAttr("name", tags.get("name"));
        }
        // The land−water cut in postProcessTileFeatures can only subtract water
        // that's present in the tile, so water must exist at every zoom land
        // does — at z<4 the Great Lakes rendered as land. Planetiler's pixel-size
        // dropping prunes small lakes at low zooms on its own.
        waterFeature.setMinZoom(0);
      }

      // Named water bodies: bays, straits, seas and oceans. None of them are natural=water, so
      // the biggest names a chart carries — Chesapeake Bay, Kattegat, Strait of Gibraltar —
      // come from nowhere else. A label point rather than the area: nothing renders the area,
      // and one point places the name once instead of once per tile it crosses.
      String seaArea = seaAreaCategory(tags);
      if (seaArea != null && sf.canBePolygon() && tags.containsKey("name")) {
        try {
          double areaKm2 = sf.areaMeters() / 1e6;
          features
              .pointOnSurface("sea_area")
              .setAttr("name", tags.get("name"))
              .setAttr("category", seaArea)
              .setAttr("area", Math.round(areaKm2))
              .setMinZoom(labelMinZoom(areaKm2));
        } catch (GeometryException e) {
          System.err.println("Error measuring sea area for OSM ID " + sf.id() + ": " + e);
        }
      }

      // Extract wetland / intertidal areas relevant for navigation:
      // tidal flats ("Wattenmeer"), salt marshes, mud and shoals that fall
      // dry between high and low water. These lie in the intertidal zone
      // below the coastline, so they are rendered on top of water/bathymetry
      // and are NOT cut out of the land polygons.
      String wetland = (String) tags.get("wetland");
      boolean isWetland =
          "wetland".equals(natural) || "mud".equals(natural) || "shoal".equals(natural);
      if (isWetland && sf.canBePolygon()) {
        FeatureCollector.Feature wetlandFeature = features.polygon("wetland");
        wetlandFeature.setAttr("type", "wetland");

        // category describes what kind of intertidal/wetland area it is
        // (e.g. "tidalflat", "saltmarsh", "mud", "shoal")
        String wetlandCategory = wetland != null ? wetland : natural;
        wetlandFeature.setAttr("category", wetlandCategory);

        if (tags.get("surface") != null) {
          wetlandFeature.setAttr("surface", tags.get("surface"));
        }
        if (tags.containsKey("name")) {
          wetlandFeature.setAttr("name", tags.get("name"));
        }
        wetlandFeature.setMinZoom(7).setBufferPixels(4);
      }

      // Extract waterways (canals, rivers, fairways, ...) as linestrings.
      // Navigable waterways are the most relevant; minor ditches/drains are
      // kept but only appear at higher zoom levels.
      String waterway = (String) tags.get("waterway");
      if (waterway != null && sf.canBeLine()) {
        FeatureCollector.Feature waterwayFeature = features.line("waterway");
        waterwayFeature.setAttr("type", "waterway");
        waterwayFeature.setAttr("category", waterway);
        if (tags.containsKey("name")) {
          waterwayFeature.setAttr("name", tags.get("name"));
        }

        // major navigable waterways appear earlier than minor ones
        int minZoom =
            switch (waterway) {
              case "river", "canal", "fairway" -> 8;
              case "stream", "tidal_channel", "lock", "dock" -> 11;
              default -> 13; // drain, ditch, etc.
            };
        waterwayFeature.setMinZoom(minZoom).setBufferPixels(4);
      }
    }

    // Process seamarks
    Map<String, Object> attrs = Seamark.extractSeamarkAttributes(sf);
    String type = (String) attrs.get("type");
    if (type != null) {
      // add seamark to vector tile
      attrs.put("osm_id", sf.id());
      // anyGeometry() makes a polygon of any closed way, which is wrong for the types that are
      // linear however they're drawn — a TSS lane or a cable loop is never an area.
      int rank = SeamarkPriority.rank(attrs);

      // A landmark is charted as a symbol at a position, so an outlined one ships as its label
      // point alone: the outline is bytes no layer draws, and a style that predates the
      // landmarks layer's point-only filter would draw a second symbol from it.
      if (sf.isPoint() || !"landmark".equals(type)) {
        FeatureCollector.Feature feature =
            sf.canBeLine() && ALWAYS_LINEAR.contains(type)
                ? features.line("seamark")
                : features.anyGeometry("seamark");
        attrs.forEach((k, v) -> feature.setAttr(k, v));
        feature.setId(featureId(sf));
        feature.setMinZoom(SeamarkZoomRules.getMinZoom(attrs));

        // Which budget the feature draws from. Rank itself stays in the pipeline —
        // postProcessTileFeatures recomputes it from these same attributes and emits only the
        // per-cell position the style thresholds on.
        feature.setAttr("family", SeamarkPriority.family(attrs));
        feature.setSortKey(rank);
      }

      // add labels for small polygons in low zoomlevels, and the one point an outlined landmark
      // ships as; point sources are already points — a second centroid would duplicate them
      if (!sf.isPoint()
          && ("harbour".equals(type)
              || "landmark".equals(type)
              || "light_major".equals(type)
              || "light_minor".equals(type))) {
        FeatureCollector.Feature labelFeature =
            sf.canBePolygon() ? features.pointOnSurface("seamark") : features.centroid("seamark");
        attrs.forEach((k, v) -> labelFeature.setAttr(k, v));
        labelFeature.setAttr("osm_id", sf.id());
        labelFeature.setAttr("family", SeamarkPriority.family(attrs));
        labelFeature.setId(featureId(sf));
        labelFeature.setSortKey(rank);
        labelFeature.setMinZoom(SeamarkZoomRules.getMinZoom(attrs));
      }

      // add sector-lights (Arcs und Rays) to vector tile
      if (sf.tags().containsKey("seamark:light:1:colour")) {
        try {
          List<Lights.LightGeometry> lightGeometries = Lights.extractLightGeometries(sf, type);
          for (Lights.LightGeometry lightGeom : lightGeometries) {
            FeatureCollector.Feature lightFeature = features.geometry("light", lightGeom.geometry);
            // the namespaced id is what followHost joins on; osm_id stays for inspection
            lightFeature.setId(featureId(sf));
            lightFeature.setAttr("osm_id", sf.id());
            lightFeature.setAttr("type", type);
            lightGeom.attrs.forEach((k, v) -> lightFeature.setAttr(k, v));
            lightFeature.setMinZoom(SeamarkZoomRules.getLightMinZoom(attrs));
          }
        } catch (Exception e) {
          System.err.println("Error generating light geometries for OSM ID " + sf.id() + ": " + e);
        }
      }
    }
  }

  @Override
  public Map<String, List<VectorTile.Feature>> postProcessTileFeatures(
      TileCoord tileCoord, Map<String, List<VectorTile.Feature>> layers) {
    List<VectorTile.Feature> seamarks = layers.get("seamark");
    if (seamarks != null && !seamarks.isEmpty()) {
      List<VectorTile.Feature> numbered =
          numberPerCell(adoptColocatedLights(seamarks, tileCoord), tileCoord.z());
      layers.put("seamark", numbered);
      List<VectorTile.Feature> lights = layers.get("light");
      if (lights != null && !lights.isEmpty()) {
        layers.put("light", followHost(lights, numbered, seamarks));
      }
    }

    List<VectorTile.Feature> landFeatures = layers.get("land");
    List<VectorTile.Feature> waterFeatures = layers.get("water");

    if (landFeatures != null && !landFeatures.isEmpty()) {
      try {
        // Cut every water polygon out of land. Seascape treats all OSM water as
        // water (unknown depth where unsurveyed), so whatever it renders shows
        // through the hole with the OSM shoreline as the edge.
        List<VectorTile.Feature> coastlines =
            landFeatures.stream()
                .filter(feature -> feature.geometry().geomType() == GeometryType.LINE)
                .toList();
        List<VectorTile.Feature> polygons =
            landFeatures.stream()
                .filter(feature -> feature.geometry().geomType() == GeometryType.POLYGON)
                .toList();
        Geometry allLand = unionGeometries(polygons);
        Geometry allWater = waterFeatures == null ? null : unionGeometries(waterFeatures);

        if (allLand != null && allWater != null) {
          // Coastline ways across the water that this cut removes from the land would draw
          // a line over open water; trim them against exactly that removed land.
          coastlines = trimCoastlines(coastlines, allLand.intersection(allWater));
          allLand = allLand.difference(allWater);
        }
        if (allLand != null) allLand = cleanLand(allLand, tileCoord.z() < maxzoom);

        // Replace land polygons with the cut result, but keep the original coastline ways.
        // If land is empty (water fully covers it), the lines still stay: they are the charted
        // shoreline itself, not a derived edge of the removed fill.
        if ((allLand == null || allLand.isEmpty()) && coastlines.isEmpty()) {
          layers.remove("land");
        } else {
          List<VectorTile.Feature> replacement = new ArrayList<>();
          if (allLand != null && !allLand.isEmpty()) {
            replacement.add(
                new VectorTile.Feature(
                    "land", 1, VectorTile.encodeGeometry(allLand), new HashMap<>()));
          }
          replacement.addAll(coastlines);
          layers.put("land", replacement);
        }
      } catch (Exception e) {
        // An ERR line stops bin/build-planet publishing: the tile would ship uncut and unfiltered.
        LOGGER.error("Error cutting water from land for tile " + tileCoord, e);
      }
    }

    return layers;
  }

  /**
   * A lit aid standing on a structure lends the structure its reach. Mappers chart a lit corner
   * turbine as two co-located nodes — the turbine landmark and a light — which land in different
   * families and thin independently: the light survived while its turbine lost the structure budget
   * to unlit mid-field peers, exactly inverting the selection a farm needs. "Standing on" is a
   * distance on the ground, not on screen: a fixed pixel radius spans kilometres at z6, where a
   * windmill would inherit a nearby lighthouse's reach and outrank the marks a mariner needs.
   */
  private static List<VectorTile.Feature> adoptColocatedLights(
      List<VectorTile.Feature> features, TileCoord tile) {
    List<CoordinateXY> lights = new ArrayList<>();
    List<Object> reaches = new ArrayList<>();
    for (VectorTile.Feature feature : features) {
      if (feature.geometry().geomType() != GeometryType.POINT) continue;
      Object family = feature.tags().get("family");
      if (!SeamarkPriority.MINOR_AID.equals(family) && !SeamarkPriority.MAJOR_AID.equals(family))
        continue;
      Object range = feature.tags().get("light_range");
      if (range == null) continue;
      lights.add(feature.geometry().firstCoordinate());
      reaches.add(range);
    }
    if (lights.isEmpty()) return features;
    double n = 1 << tile.z();
    List<VectorTile.Feature> out = new ArrayList<>(features.size());
    for (VectorTile.Feature feature : features) {
      if (feature.geometry().geomType() == GeometryType.POINT
          && SeamarkPriority.STRUCTURE.equals(feature.tags().get("family"))
          && feature.tags().get("light_range") == null) {
        CoordinateXY at = feature.geometry().firstCoordinate();
        // Web Mercator stretches ground distance by cosh(y) at world y. Tile coordinates arrive
        // rounded to a 1/16 px grid, so the pair may sit up to one diagonal step further apart
        // than on the ground. Allowing that step means that wherever a step outgrows 20 m (below
        // z9 at 52°N), a light up to a step away still adopts: about 130 m at z6 and 530 m at z4
        // there. Nothing finer survives the rounding.
        double stretch = Math.cosh(Math.PI * (1 - 2 * (tile.y() + at.y / 256) / n));
        double radius =
            COLOCATED_KM * 256 * n * stretch / EARTH_CIRCUMFERENCE_KM + Math.sqrt(2) / 16;
        int nearest = -1;
        for (int i = 0; i < lights.size(); i++) {
          CoordinateXY light = lights.get(i);
          double distance = Math.hypot(at.x - light.x, at.y - light.y);
          if (distance <= radius) {
            radius = distance;
            nearest = i;
          }
        }
        if (nearest >= 0)
          feature = feature.copyWithExtraAttrs(Map.of("light_range", reaches.get(nearest)));
      }
      out.add(feature);
    }
    return out;
  }

  /**
   * Numbers each point by its position among its own presentation family within a grid cell, most
   * important first, and writes that back as {@code cell_rank}. The style decides how many of a
   * family survive at a given zoom by thresholding this, so retuning that number costs a page
   * reload rather than a planet build.
   *
   * <p>This runs once per output tile and therefore once per zoom, which is what makes the
   * numbering scale-aware: the same 32-pixel cell holds one buoy at z14 and forty at z8. A cell
   * straddling a tile boundary is split, so a feature can number differently on either side of a
   * seam — the same artefact the label grids already have, and tolerable at this cell size.
   */
  private static List<VectorTile.Feature> numberPerCell(
      List<VectorTile.Feature> features, int zoom) {
    Map<String, List<VectorTile.Feature>> cells = new LinkedHashMap<>();
    List<VectorTile.Feature> out = new ArrayList<>(features.size());
    for (VectorTile.Feature feature : features) {
      if (feature.geometry().geomType() != GeometryType.POINT) {
        out.add(feature);
        continue;
      }
      CoordinateXY at = feature.geometry().firstCoordinate();
      String cell =
          feature.tags().get("family")
              + "/"
              + Math.floorDiv((int) at.x, CELL_PIXELS)
              + "/"
              + Math.floorDiv((int) at.y, CELL_PIXELS);
      cells.computeIfAbsent(cell, key -> new ArrayList<>()).add(feature);
    }
    int cap = cellCap(zoom);
    for (List<VectorTile.Feature> cell : cells.values()) {
      // the id tiebreak makes equal ranks deterministic — a wind farm's turbines all tie, and
      // without it the survivors follow whatever input order planetiler happened to supply,
      // reshuffling the representative set between builds
      cell.sort(
          Comparator.<VectorTile.Feature>comparingInt(
                  feature -> SeamarkPriority.rank(feature.tags()))
              .thenComparingLong(VectorTile.Feature::id));
      for (int i = 0; i < cell.size(); i++) {
        VectorTile.Feature feature = cell.get(i);
        // The cap is a storage backstop, and it must not decide a safety question the style owns:
        // a hazard the mariner could set a safety depth around keeps its true cell_rank and rides
        // past the cap, for the style's exemption to find.
        if (i >= cap && !SeamarkPriority.neverCapped(feature.tags())) continue;
        out.add(feature.copyWithExtraAttrs(Map.of("cell_rank", i)));
      }
    }
    return out;
  }

  /**
   * Sector arcs and legs are generated geometry in their own layer, so they carry no position in a
   * cell of their own and would otherwise outlive the light that casts them — a thinned buoy
   * leaving its sectors drawn over empty water. Join each on `osm_id` to the mark it belongs to and
   * inherit that mark's budget.
   *
   * <p>An arc is wider than the tiles it is cut into, so a tile can hold a fragment of a ring whose
   * light it does not: a hostless join is ambiguous between "the light lies in a neighbouring tile"
   * and "the light was capped out of this one". The original seamark list disambiguates. A capped
   * host takes its geometry with it — an arc without its light drew, then flickered back in a zoom
   * later when the re-tiled cell gave the host a rank again. A true cross-tile fragment is kept
   * as-is, because amputating every ring at a tile edge is worse.
   */
  private static List<VectorTile.Feature> followHost(
      List<VectorTile.Feature> lights,
      List<VectorTile.Feature> hosts,
      List<VectorTile.Feature> beforeCap) {
    // The join key is the mvt feature id, which processFeature sets to the namespaced
    // featureId() on hosts and light geometry alike — raw OSM ids collide across the
    // node/way/relation namespaces and must not be joined on.
    Map<Long, VectorTile.Feature> byId = new HashMap<>();
    for (VectorTile.Feature host : hosts) {
      // a polygon host carries no cell_rank; its label point does, and shares the id
      if (host.id() > 0 && host.tags().get("cell_rank") != null) byId.putIfAbsent(host.id(), host);
    }
    Set<Long> inTile = new HashSet<>();
    for (VectorTile.Feature seamark : beforeCap) {
      if (seamark.id() > 0) inTile.add(seamark.id());
    }
    List<VectorTile.Feature> out = new ArrayList<>(lights.size());
    for (VectorTile.Feature light : lights) {
      VectorTile.Feature host = byId.get(light.id());
      if (host == null) {
        if (!inTile.contains(light.id())) out.add(light);
        continue;
      }
      Map<String, Object> inherited = new HashMap<>();
      inherited.put("cell_rank", host.tags().get("cell_rank"));
      Object family = host.tags().get("family");
      if (family != null) inherited.put("family", family);
      out.add(light.copyWithExtraAttrs(inherited));
    }
    return out;
  }

  /**
   * Below the top zoom, drops islands and ponds under 1 px², the same floor Planetiler applies to
   * every other polygon. Land opts out of that floor so the shapefile's grid cells survive until
   * the union, which leaves every skerry and pond whole: one z4 tile over Scandinavia carried 8.6k
   * rings, nearly all specks, and ran MapLibre Native out of memory on an iPad. A ring clipped at
   * the tile's buffer edge is only part of its feature, so it stays rather than being judged by the
   * piece; the shared edge then matches the neighbouring tile. Nothing is simplified here, for the
   * same reason: per-tile simplification steps the coastline at seams.
   *
   * <p>Rings are always re-oriented, because the overlay winds shells the opposite way to MVT and
   * strict decoders reject the tile.
   */
  static Geometry cleanLand(Geometry land, boolean dropSpecks) {
    if (dropSpecks) {
      double edge = 256 + LandPolygons.BUFFER_PIXELS;
      Envelope inside =
          new Envelope(-LandPolygons.BUFFER_PIXELS, edge, -LandPolygons.BUFFER_PIXELS, edge);
      inside.expandBy(-1e-6);
      java.util.function.Predicate<LinearRing> speck =
          ring ->
              inside.contains(ring.getEnvelopeInternal())
                  && Area.ofRing(ring.getCoordinateSequence()) < 1;
      List<Polygon> kept = new ArrayList<>();
      for (int i = 0; i < land.getNumGeometries(); i++) {
        // An island in a dropped pond is a speck too, so nothing kept overlaps.
        if (!(land.getGeometryN(i) instanceof Polygon polygon)
            || speck.test(polygon.getExteriorRing())) continue;
        List<LinearRing> holes = new ArrayList<>();
        for (int h = 0; h < polygon.getNumInteriorRing(); h++) {
          if (!speck.test(polygon.getInteriorRingN(h))) holes.add(polygon.getInteriorRingN(h));
        }
        kept.add(
            land.getFactory()
                .createPolygon(polygon.getExteriorRing(), holes.toArray(new LinearRing[0])));
      }
      land = land.getFactory().buildGeometry(kept);
    }
    // normalize() winds shells clockwise in y-up terms; MVT's y-down space wants the reverse.
    return land.norm().reverse();
  }

  /** Water narrower than twice this is a mapping overlap, not a river mouth; tile pixels. */
  static final double COASTLINE_WATER_MIN_HALF_WIDTH_PIXELS = 1;

  /** A coastline within this of the water it crosses counts as crossing it; tile pixels. */
  static final double COASTLINE_WATER_TOLERANCE_PIXELS = 0.5;

  /**
   * Mappers often run the coastline straight across a river mouth and chart the river beyond it as
   * a water area on the land side. The land fill is cut back to that water, so the coastline way
   * there has water on both sides and would draw a line across the river. This cuts the coastline
   * where it borders land that is water after all ({@code drowned}: land polygons intersected with
   * water polygons).
   *
   * <p>A coastline running along a riverbank has the river on its sea side and keeps its line.
   * Where a water polygon merely overlaps the coastline by a few metres, the drowned slivers are
   * opened away first, so the line is not broken into dashes.
   */
  static List<VectorTile.Feature> trimCoastlines(
      List<VectorTile.Feature> coastlines, Geometry drowned)
      throws com.onthegomap.planetiler.geo.GeometryException {
    if (coastlines.isEmpty() || drowned.isEmpty()) return coastlines;
    Envelope reach = new Envelope(drowned.getEnvelopeInternal());
    reach.expandBy(COASTLINE_WATER_TOLERANCE_PIXELS);
    Geometry across = null;
    List<VectorTile.Feature> kept = new ArrayList<>();
    for (VectorTile.Feature feature : coastlines) {
      Geometry line = feature.geometry().decode();
      if (!line.getEnvelopeInternal().intersects(reach)) {
        kept.add(feature);
        continue;
      }
      if (across == null) {
        across =
            drowned
                .buffer(-COASTLINE_WATER_MIN_HALF_WIDTH_PIXELS)
                .buffer(COASTLINE_WATER_MIN_HALF_WIDTH_PIXELS + COASTLINE_WATER_TOLERANCE_PIXELS);
      }
      if (across.isEmpty() || !line.intersects(across)) {
        kept.add(feature);
        continue;
      }
      Geometry dry = line.difference(across);
      if (dry.isEmpty()) continue;
      kept.add(
          new VectorTile.Feature(
              feature.layer(), feature.id(), VectorTile.encodeGeometry(dry), feature.tags()));
    }
    return kept;
  }

  private static Geometry unionGeometries(List<VectorTile.Feature> features)
      throws com.onthegomap.planetiler.geo.GeometryException {
    // Cascaded union: low-zoom tiles hold tens of thousands of land grid
    // cells, and pairwise union is O(n²) over them.
    List<Geometry> geoms = new ArrayList<>();
    for (VectorTile.Feature f : features) {
      geoms.add(f.geometry().decode());
    }
    if (geoms.isEmpty()) return null;
    return org.locationtech.jts.operation.union.UnaryUnionOp.union(geoms);
  }
}
