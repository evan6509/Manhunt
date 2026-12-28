"""Explicit supported Fabric targets; Docker and Velocity retain the 26.2 path."""
from release_version import properties


def targets():
    return properties()['minecraft_targets'].split(',')


def target(minecraft='26.2'):
    props = properties()
    if minecraft not in targets():
        raise ValueError(f'Unsupported Minecraft target: {minecraft}')
    suffix = '' if minecraft == '26.2' else '_' + minecraft.replace('.', '_')
    api = props['fabric_version' + suffix]
    loader = props.get('loader_version' + suffix, props['loader_version'])
    return dict(minecraft=minecraft, fabric_version=api,
                fabric_minimum='>=' + api.split('+')[0],
                loader_minimum='>=' + loader)
