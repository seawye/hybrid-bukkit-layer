/* The example's hybrid.lifecycle table: static C data pointing at a Go function. */
/* SPDX-License-Identifier: Apache-2.0 */
#include "_cgo_export.h"

const HybridLifecycle *example_lifecycle(void) {
    static HybridLifecycle table;
    table.size = sizeof table;
    table.major = HYBRID_LIFECYCLE_MAJOR;
    table.minor = 0;
    table.data_dir = exampleDataDir;
    return &table;
}
