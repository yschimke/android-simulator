# fbjni's prefab package, pointing at the host build (spike.sh passes the paths).
add_library(fbjni::fbjni SHARED IMPORTED)
set_target_properties(fbjni::fbjni PROPERTIES
  IMPORTED_LOCATION "${FBJNI_HOST_LIB}"
  INTERFACE_INCLUDE_DIRECTORIES "${FBJNI_HOST_INCLUDE}")
