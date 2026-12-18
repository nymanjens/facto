const scalajsConfig = require('./scalajs.webpack.config');

module.exports = Object.assign(
  {},
  scalajsConfig,
  {
    node: {
      fs: "empty",
    },
    resolve: Object.assign({}, scalajsConfig.resolve, {
      symlinks: false,
    }),
  }
);
