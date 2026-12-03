# hermes-engine's prefab package, pointing at the host build (spike.sh passes the paths).
add_library(hermes-engine::hermesvm SHARED IMPORTED)
set_target_properties(hermes-engine::hermesvm PROPERTIES
  IMPORTED_LOCATION "${HERMES_HOST_LIB}"
  INTERFACE_INCLUDE_DIRECTORIES "${HERMES_HOST_INCLUDE}")
