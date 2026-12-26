# Experimental Mali memory backend

Status: investigation and design gates only. This document does not claim that Mali support is implemented.

Branch: `feature/mali-memory-backend`

## Why the current backend cannot start on this Mali driver

The current guest-memory implementation has two ways to make Vulkan memory visible at the guest's original CPU virtual address:

- `VK_EXT_map_memory_placed` through `vkMapMemory2KHR`.
- An implementation-dependent exported-memory FD alias, but only after a bidirectional fixed-address `mmap` probe succeeds.

Device probing on the target Mali-G615 MC2 reported neither path usable. The placed-map probe failed because the required entry points/features were absent; the exported-memory path failed during allocation. The current `can_place()` gate therefore rejects normal game memory pools. `vka_mem_mapped()` is only a self-test allocation mapped wherever the driver chooses; it is explicitly not a valid substitute for game pools at their original addresses.

Relevant implementation:
- `engine/gfx/vk_android/vka_dev.c`: extension/feature detection and runtime probes.
- `engine/gfx/vk_android/vka_mem.c`: placement, segment lookup, pool lifetime and give-back.
- `engine/gfx/vk_android/vka_fd_alias.h`: optional exported-memory alias probe.

## Address consumers that a replacement must preserve

The current memory API is more than a pool allocator:

1. `vka_addr()` resolves a guest range to one Vulkan buffer, offset and optional device address. A number of draw/dispatch paths require the entire range to fit one segment.
2. `vka_addr_run()` and `vka_gpu_addr_run()` resolve partial runs, including NVN virtual-pool mappings. Callers may iterate across runs or queue a join.
3. `gpb_addr()` exposes the buffer/offset form to the NVN replay.
4. `vka_pool_bda()` supplies the device address used by shader-visible binding tables.
5. `vka_mem_chunks()` and `gmem_map()` build the raw-global-memory table. The shader translator uses its per-pool delta (device address minus guest address) to turn guest pointers loaded at runtime into physical storage-buffer pointers. The table also has a sink for addresses outside known pools.
6. Sparse virtual-pool windows bind pieces of physical memory in virtual order. A replacement must not silently break those mappings.
7. Texture upload/tracking and linear-texture write-back also depend on the guest memory contents remaining coherent with GPU work.

The raw-global-memory translation is especially important: changing only the C lookup functions is insufficient if the shader-visible device-address table no longer describes the same guest ranges.

## Candidate direction to evaluate: offset-backed pool allocations

A possible non-placed backend is to keep guest pages as ordinary host memory and give each GPU-visible pool range a Vulkan backing allocation at a driver-chosen address. The host would maintain an explicit mapping:

`guest range -> VkBuffer / allocation + buffer offset + device address`

The existing segment table and generation-based caches suggest a useful abstraction boundary, but this is not yet a proven implementation design.

Potential benefits:
- It avoids requiring the GPU allocation to be mapped over the guest's virtual address.
- The raw-global-memory table can in principle continue to publish a per-range device-address delta.
- A buffer range can be represented by a buffer plus offset without changing the guest address itself.

Unresolved, blocking questions:
- **CPU/GPU coherence:** placed memory currently gives CPU and GPU the same bytes. A separate backing store needs correct upload of CPU writes before GPU reads, download of GPU writes before CPU reads, and ordering around fences and command submissions.
- **Write discovery:** raw global stores have a GPU write log, but ordinary storage-buffer, index/vertex, indirect and linear-texture writes must all be covered by existing or new tracking. A missed write can become stale guest data or a later incorrect upload.
- **Aliasing:** two guest virtual ranges may refer to the same physical pool bytes. They must not become divergent copies.
- **Range shape:** descriptors and shader operations sometimes need a single contiguous buffer range; a translation that works only for isolated small accesses is not sufficient.
- **NVN virtual pools:** sparse buffer windows currently bind physical segment memory directly. The replacement must either preserve that behavior with compatible allocations or provide an equivalent mapping.
- **Lifetime and memory pressure:** backing allocations must be released at the right fence/pool lifetime, and must not eagerly commit the full size of large reserved pools.
- **Texture storage:** tracked textures and linear textures need a defined upload/write-back path under separate backing memory.
- **Device-address support:** raw global access requires valid shader device addresses and storage-buffer usage on the selected memory types.

This candidate must be rejected or revised if any of these cannot be handled without changing guest-visible semantics.

## Work sequence and acceptance gates

### 1. Finish the consumer audit
- Enumerate every caller of `vka_addr`, `vka_addr_run`, `vka_gpu_addr_run`, `gpb_addr`, `vka_pool_bda`, and `vka_mem_chunks`.
- Classify each use as CPU read, CPU write, GPU read, GPU write, descriptor binding, raw shader pointer, texture storage, or sparse mapping.
- Trace all synchronization and dirty/write tracking for each class.

### 2. Specify the backing/coherency contract
- Define ownership and dirty states for each guest range/page.
- Define upload and download points relative to replay submissions and timeline fences.
- Define alias identity and lifetime rules.
- Define behavior for unsupported or partially mapped ranges. Never return a successful lookup for data that is not coherent.

### 3. Implement an isolated backend behind an explicit mode
- Keep the existing placed-map and FD-alias paths unchanged for devices that pass their probes.
- Do not weaken capability checks or pretend the self-test mapping is a game-pool mapping.
- Keep the new backend opt-in until its full self-test passes.

### 4. Test before enabling games
A backend self-test must cover:
- CPU writes followed by shader reads.
- Shader writes followed by CPU reads.
- Raw pointer loads/stores and atomics through the global-memory table.
- Multiple pools, partial ranges, adjacent ranges and ranges crossing backing-allocation boundaries.
- Aliased virtual pools and sparse virtual-pool windows.
- Linear textures and tracked texture re-upload/write-back.
- Pool finalization while submissions are in flight.
- Memory-pressure behavior and large reserved pools.

### 5. Keep unrelated compatibility work separate
The target driver's missing BC texture-compression formats are a separate capability gap. They may require format conversion or a texture fallback, but they are not a substitute for fixing guest-memory visibility and should be tracked independently.

## Current conclusion

The target device's failed placed-map and FD-alias probes explain why the current backend cannot expose ordinary game pools to the GPU. An offset-backed design is worth evaluating, but no safe implementation should be merged until the consumer audit and coherency contract are complete. No runtime capability has been bypassed in this branch.


## Initial call-site audit (source reviewed on this branch)

The first consumer pass confirms that these APIs are used by real replay paths, not only by the memory module:

- `vka_draw.c`: GPU buffer reads/writes and virtual-pool resolution; CPU reads for uniform data; raw global-memory table construction; index buffers, indirect draw/dispatch arguments, and vertex rebinds. These include both whole-range lookups (`vka_gpu_addr`) and run-based lookups (`vka_gpu_addr_run`).
- `vka_tex_sync.c`: linear texture upload/copy paths use whole-range `vka_addr` and row/run `vka_addr_run`. A backend cannot assume that all texture storage is copied through a generic descriptor path.
- `vka_tex.c`: a texture may use pool-backed storage only when its memory requirements fit the guest pool range and `vka_addr` resolves it. This is a distinct storage path from ordinary optimal-tiled Vulkan images.
- `vka_tbuf.c`: texel buffers and sampled-image buffer views resolve virtual-pool ranges through `vka_gpu_addr_run`.
- `vka_shader.c`: shader/program data can be copied from guest addresses after checking `vka_addr`.
- `vka_mem.c`: virtual-pool resolution walks sparse mappings to physical addresses, may place missing physical ranges, and may queue joins when a single GPU buffer range crosses segments. Pool BDA and the raw global-memory chunks are derived from segment device addresses.

This pass also clarifies an important distinction: not every guest memory read is a GPU buffer binding. Some code reads guest bytes on the CPU, while other code binds a Vulkan buffer directly, and raw shader pointers use a shader-visible table of device-address deltas. Those cases need separate, explicit synchronization rules in an offset-backed implementation.

The call-site pass is not yet exhaustive across every source file in the repository. In particular, the next pass must inspect the NVN pool/vpool lifetime hooks, texture dirty tracking and upload scheduling, write-log handling, and sparse buffer window binding before any production code change.
