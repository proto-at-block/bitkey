# Loaded by the W3 pyOCD GDB server before programming.
def will_init_target(target, init_sequence):
    # Running W3 firmware can stall AP accesses longer than pyOCD's default budget.
    def configure_transfers():
        target.session.probe._link._protocol.transfer_configure(wait_retry=16384)

    init_sequence.insert_after('dp_init', ('transfer_retry', configure_transfers))


def did_connect():
    for region in target.memory_map.iter_matching_regions(type=MemoryType.FLASH):
        if (target.part_number == 'EFR32MG24B010F1536IM48'
                and region.start == 0x08000000 and region.length == 0x180000
                and region.sector_size == 0x2000 and region.page_size == 0x3000):
            # The pinned Gecko pack declares 12 KiB pages for 8 KiB sectors.
            region.page_size = region.sector_size
        if (min(region.page_size, region.sector_size) <= 0
                or max(region.page_size, region.sector_size) % min(region.page_size, region.sector_size)):
            raise ValueError('CMSIS pack flash pages do not tile erase sectors')
